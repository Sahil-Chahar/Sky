// Sky · real on-device inference through llama.cpp (core C API only; no `common` lib).
//
// Kotlin peer: com.example.engine.LlamaNativeBridge
//   nativeInitBackend(nativeLibDir)            -> loads ggml CPU backend variants from the APK lib dir
//   nativeLoadModel(path, nCtx, nThreads, gpu) -> opaque handle (0 on failure; see nativeLastError)
//   nativeGenerate(handle, roles, contents, ...)-> streams UTF-8 byte chunks into a Kotlin callback
//   nativeCancelCompletion / nativeFreeModel / nativeModelInfo / nativeSystemInfo / nativeLastError
//
// Notes
//  * Pieces are emitted only on complete UTF-8 boundaries and delivered as byte[] (JNI
//    NewStringUTF cannot represent 4-byte sequences such as emoji and aborts under CheckJNI).
//  * The prompt is rendered with the chat template embedded in the GGUF (falls back to ChatML) and
//    the oldest turns are dropped natively until prompt + max_new_tokens fits in n_ctx.
//  * Generation is serialised by a per-engine mutex; free waits for an in-flight generation.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define LOG_TAG "SkyLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct Engine {
    llama_model*       model = nullptr;
    llama_context*     ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    int                n_ctx = 0;
    int                n_batch = 512;
    int                n_ctx_train = 0;
    std::string        chat_template;  // empty -> ChatML fallback
    std::atomic<bool>  cancel{false};
    std::mutex         gen_mutex;
};

std::mutex  g_state_mutex;
bool        g_backend_ready = false;
std::string g_last_error;

void set_error(const std::string& msg) {
    {
        std::lock_guard<std::mutex> lock(g_state_mutex);
        g_last_error = msg;
    }
    LOGE("%s", msg.c_str());
}

void log_cb(enum ggml_log_level level, const char* text, void* /*user*/) {
    if (!text) return;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: __android_log_print(ANDROID_LOG_ERROR, "ggml", "%s", text); break;
        case GGML_LOG_LEVEL_WARN:  __android_log_print(ANDROID_LOG_WARN,  "ggml", "%s", text); break;
        case GGML_LOG_LEVEL_INFO:  __android_log_print(ANDROID_LOG_INFO,  "ggml", "%s", text); break;
        default: break;  // drop DEBUG / CONT spam
    }
}

void ensure_backend(const char* native_lib_dir) {
    std::lock_guard<std::mutex> lock(g_state_mutex);
    if (g_backend_ready) return;
    llama_log_set(log_cb, nullptr);
    if (native_lib_dir && native_lib_dir[0] != '\0') {
        LOGI("Loading ggml backends from %s", native_lib_dir);
        ggml_backend_load_all_from_path(native_lib_dir);
    }
    llama_backend_init();
    g_backend_ready = true;
}

bool abort_cb(void* data) {
    auto* e = static_cast<Engine*>(data);
    return e && e->cancel.load(std::memory_order_relaxed);
}

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return std::string();
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

// Number of leading bytes of `s` that form complete UTF-8 sequences.
size_t utf8_complete_prefix(const std::string& s) {
    const size_t n = s.size();
    if (n == 0) return 0;
    size_t i = n;
    int back = 0;
    while (i > 0 && back < 4 && (static_cast<unsigned char>(s[i - 1]) & 0xC0) == 0x80) {
        --i;
        ++back;
    }
    if (i == 0) return n;  // only stray continuation bytes: let the decoder replace them
    const unsigned char lead = static_cast<unsigned char>(s[i - 1]);
    const size_t need = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : 1;
    const size_t have = n - (i - 1);
    return have < need ? (i - 1) : n;
}

std::vector<llama_token> tokenize(const llama_vocab* vocab, const std::string& text) {
    int n = -llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()),
                            nullptr, 0, /*add_special=*/true, /*parse_special=*/true);
    if (n <= 0) return {};
    std::vector<llama_token> toks(static_cast<size_t>(n));
    int got = llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()),
                             toks.data(), n, true, true);
    if (got < 0) return {};
    toks.resize(static_cast<size_t>(got));
    // Many templates already render the BOS text; avoid a doubled BOS.
    const llama_token bos = llama_vocab_bos(vocab);
    if (toks.size() > 1 && bos >= 0 && toks[0] == bos && toks[1] == bos) {
        toks.erase(toks.begin());
    }
    return toks;
}

// Render messages [first..] (plus an optional leading system message) with the model template.
bool render_prompt(const Engine* e,
                   const std::vector<std::string>& roles,
                   const std::vector<std::string>& contents,
                   bool has_system,
                   size_t first,
                   std::string& out) {
    std::vector<llama_chat_message> msgs;
    size_t total_chars = 0;
    if (has_system) {
        msgs.push_back({roles[0].c_str(), contents[0].c_str()});
        total_chars += contents[0].size() + roles[0].size();
    }
    for (size_t i = first; i < roles.size(); ++i) {
        if (has_system && i == 0) continue;
        msgs.push_back({roles[i].c_str(), contents[i].c_str()});
        total_chars += contents[i].size() + roles[i].size();
    }
    if (msgs.empty()) return false;

    const char* tmpl = e->chat_template.empty() ? nullptr : e->chat_template.c_str();
    std::vector<char> buf(total_chars * 2 + 1024);
    int32_t n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true,
                                          buf.data(), static_cast<int32_t>(buf.size()));
    const char* used_tmpl = tmpl;
    if (n < 0) {
        // Template not understood by the built-in matcher: fall back to ChatML.
        used_tmpl = "chatml";
        n = llama_chat_apply_template(used_tmpl, msgs.data(), msgs.size(), true,
                                      buf.data(), static_cast<int32_t>(buf.size()));
    }
    if (n < 0) return false;
    if (static_cast<size_t>(n) > buf.size()) {
        buf.resize(static_cast<size_t>(n) + 1);
        n = llama_chat_apply_template(used_tmpl, msgs.data(), msgs.size(), true,
                                      buf.data(), static_cast<int32_t>(buf.size()));
        if (n < 0 || static_cast<size_t>(n) > buf.size()) return false;
    }
    out.assign(buf.data(), static_cast<size_t>(n));
    return true;
}

llama_sampler* build_sampler(const llama_vocab* vocab, float temp, float top_p, int top_k,
                             float min_p, float repeat_penalty, int seed) {
    llama_sampler_chain_params sp = llama_sampler_chain_default_params();
    sp.no_perf = true;
    llama_sampler* chain = llama_sampler_chain_init(sp);
    if (repeat_penalty > 1.001f) {
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
            llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, 0.0f));
    }
    if (temp <= 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        if (top_k > 0)         llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
        if (top_p < 0.999f)    llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p, 1));
        if (min_p > 0.0f)      llama_sampler_chain_add(chain, llama_sampler_init_min_p(min_p, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temp));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(
            seed < 0 ? LLAMA_DEFAULT_SEED : static_cast<uint32_t>(seed)));
    }
    return chain;
}

// Delivers `bytes` to Kotlin. Returns false if the callback asked to stop or threw.
bool emit(JNIEnv* env, jobject callback, jmethodID mid, const char* data, size_t len) {
    if (len == 0) return true;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
    if (!arr) return false;
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(data));
    const jboolean keep_going = env->CallBooleanMethod(callback, mid, arr);
    env->DeleteLocalRef(arr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return keep_going == JNI_TRUE;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeInitBackend(JNIEnv* env, jobject, jstring nativeLibDir) {
    ensure_backend(jstr(env, nativeLibDir).c_str());
}

JNIEXPORT jlong JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeLoadModel(
        JNIEnv* env, jobject, jstring modelPath, jint nCtx, jint nThreads, jboolean /*useGpu*/) {
    ensure_backend(nullptr);
    const std::string path = jstr(env, modelPath);
    if (path.empty()) {
        set_error("Model path is empty.");
        return 0;
    }

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;  // CPU backend (portable); GPU offload can be added later
    llama_model* model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) {
        set_error("llama.cpp could not load this GGUF (corrupt/incomplete download, unsupported "
                  "architecture, or not enough free RAM).");
        return 0;
    }

    auto* e = new Engine();
    e->model = model;
    e->vocab = llama_model_get_vocab(model);
    e->n_ctx_train = llama_model_n_ctx_train(model);
    if (const char* t = llama_model_chat_template(model, nullptr)) e->chat_template = t;

    int want_ctx = nCtx > 0 ? nCtx : 2048;
    if (e->n_ctx_train > 0) want_ctx = std::min(want_ctx, e->n_ctx_train);
    want_ctx = std::max(want_ctx, 256);
    const int threads = std::max(1, std::min(static_cast<int>(nThreads), 12));

    // Try the requested context, then progressively smaller ones if allocation fails.
    const int candidates[] = {want_ctx, std::min(want_ctx, 2048), std::min(want_ctx, 1024), 512};
    llama_context* ctx = nullptr;
    int last_tried = 0;
    for (int c : candidates) {
        if (c == last_tried) continue;
        last_tried = c;
        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = static_cast<uint32_t>(c);
        cp.n_batch = static_cast<uint32_t>(std::min(512, c));
        cp.n_ubatch = cp.n_batch;
        cp.n_threads = threads;
        cp.n_threads_batch = threads;
        cp.abort_callback = abort_cb;
        cp.abort_callback_data = e;
        ctx = llama_init_from_model(model, cp);
        if (ctx) {
            e->n_batch = static_cast<int>(cp.n_batch);
            break;
        }
        LOGW("Context allocation failed at n_ctx=%d, retrying smaller", c);
    }
    if (!ctx) {
        llama_model_free(model);
        delete e;
        set_error("Not enough memory to create the inference context. Pick a smaller model/quant "
                  "or lower the context size.");
        return 0;
    }
    e->ctx = ctx;
    e->n_ctx = static_cast<int>(llama_n_ctx(ctx));
    LOGI("Loaded model: n_ctx=%d (train=%d) threads=%d template=%s", e->n_ctx, e->n_ctx_train,
         threads, e->chat_template.empty() ? "none(chatml)" : "embedded");
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT jint JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeGenerate(
        JNIEnv* env, jobject, jlong handle,
        jobjectArray jroles, jobjectArray jcontents,
        jint maxNewTokens, jfloat temperature, jfloat topP, jint topK, jfloat minP,
        jfloat repeatPenalty, jint seed, jobject callback) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e || !e->ctx || !callback || !jroles || !jcontents) return -1;

    std::lock_guard<std::mutex> gen_lock(e->gen_mutex);
    e->cancel.store(false);

    const jsize n_msgs = env->GetArrayLength(jroles);
    if (n_msgs <= 0 || n_msgs != env->GetArrayLength(jcontents)) return -1;
    std::vector<std::string> roles, contents;
    roles.reserve(static_cast<size_t>(n_msgs));
    contents.reserve(static_cast<size_t>(n_msgs));
    for (jsize i = 0; i < n_msgs; ++i) {
        auto r = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        auto c = static_cast<jstring>(env->GetObjectArrayElement(jcontents, i));
        roles.push_back(jstr(env, r));
        contents.push_back(jstr(env, c));
        if (r) env->DeleteLocalRef(r);
        if (c) env->DeleteLocalRef(c);
    }

    jclass cb_cls = env->GetObjectClass(callback);
    jmethodID on_token = env->GetMethodID(cb_cls, "onToken", "([B)Z");
    if (!on_token) {
        env->ExceptionClear();
        set_error("Token callback is missing onToken(byte[]).");
        return -1;
    }

    const int max_new = std::max(1, std::min(static_cast<int>(maxNewTokens), e->n_ctx / 2));
    const int budget = e->n_ctx - max_new - 8;

    // ---- render + tokenize, dropping the oldest turns until the prompt fits ----
    const bool has_system = roles[0] == "system";
    size_t first = has_system ? 1 : 0;
    std::vector<llama_token> tokens;
    for (;;) {
        std::string prompt;
        if (!render_prompt(e, roles, contents, has_system, first, prompt)) {
            set_error("Chat template could not be applied to this conversation.");
            return -5;
        }
        tokens = tokenize(e->vocab, prompt);
        if (tokens.empty()) {
            set_error("Tokenization produced no tokens.");
            return -5;
        }
        if (static_cast<int>(tokens.size()) <= budget) break;
        // Need to drop the oldest non-system message; always keep the latest message.
        const size_t remaining = roles.size() - first;
        if (remaining <= 1) {
            set_error("The message is longer than the model context window. Shorten it or raise "
                      "the context size in Settings.");
            return -2;
        }
        ++first;
        // Keep the conversation starting on a user turn (several templates require alternation).
        while (roles.size() - first > 1 && roles[first] != "user") ++first;
    }

    // ---- prefill ----
    llama_memory_clear(llama_get_memory(e->ctx), true);
    for (size_t pos = 0; pos < tokens.size();) {
        if (e->cancel.load()) return 0;
        const int n = static_cast<int>(
            std::min<size_t>(static_cast<size_t>(e->n_batch), tokens.size() - pos));
        llama_batch batch = llama_batch_get_one(tokens.data() + pos, n);
        const int rc = llama_decode(e->ctx, batch);
        if (rc != 0) {
            if (e->cancel.load()) return 0;
            set_error("llama_decode failed during prompt processing (code " + std::to_string(rc) + ").");
            return -3;
        }
        pos += static_cast<size_t>(n);
    }

    // ---- generate ----
    llama_sampler* smpl = build_sampler(e->vocab, temperature, topP, topK, minP, repeatPenalty, seed);
    std::string pending;
    char piece[256];
    int generated = 0;
    int result = 0;

    for (int i = 0; i < max_new; ++i) {
        if (e->cancel.load()) break;
        llama_token id = llama_sampler_sample(smpl, e->ctx, -1);
        if (llama_vocab_is_eog(e->vocab, id)) break;

        int n = llama_token_to_piece(e->vocab, id, piece, sizeof(piece), 0, false);
        if (n < 0) {
            std::vector<char> big(static_cast<size_t>(-n));
            n = llama_token_to_piece(e->vocab, id, big.data(), static_cast<int32_t>(big.size()), 0, false);
            if (n > 0) pending.append(big.data(), static_cast<size_t>(n));
        } else if (n > 0) {
            pending.append(piece, static_cast<size_t>(n));
        }
        ++generated;

        const size_t cut = utf8_complete_prefix(pending);
        if (cut > 0) {
            const bool keep = emit(env, callback, on_token, pending.data(), cut);
            pending.erase(0, cut);
            if (!keep) break;
        }

        llama_batch next = llama_batch_get_one(&id, 1);
        const int rc = llama_decode(e->ctx, next);
        if (rc != 0) {
            if (!e->cancel.load()) {
                set_error("llama_decode failed during generation (code " + std::to_string(rc) + ").");
                result = -4;
            }
            break;
        }
    }

    llama_sampler_free(smpl);
    return result < 0 ? result : generated;
}

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeCancelCompletion(JNIEnv*, jobject, jlong handle) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (e) e->cancel.store(true);
}

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeFreeModel(JNIEnv*, jobject, jlong handle) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e) return;
    e->cancel.store(true);
    {
        // Wait for any in-flight generation to unwind before tearing the context down.
        std::lock_guard<std::mutex> lock(e->gen_mutex);
    }
    if (e->ctx) llama_free(e->ctx);
    if (e->model) llama_model_free(e->model);
    delete e;
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeModelInfo(JNIEnv* env, jobject, jlong handle) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e || !e->model) return env->NewStringUTF("");
    char desc[256] = {0};
    llama_model_desc(e->model, desc, sizeof(desc));
    char out[512];
    std::snprintf(out, sizeof(out), "%s\t%llu\t%llu\t%d\t%d\t%d", desc,
                  static_cast<unsigned long long>(llama_model_size(e->model)),
                  static_cast<unsigned long long>(llama_model_n_params(e->model)),
                  e->n_ctx_train, e->n_ctx, e->chat_template.empty() ? 0 : 1);
    return env->NewStringUTF(out);
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeSystemInfo(JNIEnv* env, jobject) {
    ensure_backend(nullptr);
    const char* s = llama_print_system_info();
    return env->NewStringUTF(s ? s : "");
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeLastError(JNIEnv* env, jobject) {
    std::string copy;
    {
        std::lock_guard<std::mutex> lock(g_state_mutex);
        copy = g_last_error;
    }
    return env->NewStringUTF(copy.c_str());
}

}  // extern "C"
