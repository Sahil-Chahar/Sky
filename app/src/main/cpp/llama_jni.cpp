// Sky · real on-device inference through llama.cpp (core C API only; no `common` lib).
//
// Kotlin peer: com.example.engine.LlamaNativeBridge
//   nativeInitBackend(nativeLibDir)                        -> loads ggml CPU backend variants
//   nativeLoadModel(path, nCtx, nThreads, gpu, flashAttn)  -> opaque handle (0 on failure)
//   nativePrefill(handle, roles, contents)                 -> incrementally caches draft prompt tokens
//   nativeGenerate(handle, roles, contents, ...)           -> streams UTF-8 byte chunks into callback
//   nativeResetCache(handle)                               -> clears KV cache & cached token prefix
//   nativeCancelCompletion / nativeFreeModel / nativeModelInfo / nativeSystemInfo / nativeLastError
//
// Performance notes:
//  * Auto-detects big/performance cores via sysfs `cpuinfo_max_freq` so single-token decode avoids
//    slow E-core barrier stalls, while batch prompt processing uses up to all cores (capped at 8).
//  * Enables Flash Attention (`AUTO`) and `no_perf = true` to match Termux llama.cpp throughput.
//  * Reuses the KV cache across turns AND across live typing drafts via longest common prefix.
//  * Applies `top_k` / `top_p` / `min_p` BEFORE repetition penalties so penalties never scan the
//    entire vocabulary on every token.

#include <jni.h>
#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "ggml-backend.h"
#include "llama.h"

#define LOG_TAG "SkyLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct Engine {
    llama_model*             model = nullptr;
    llama_context*           ctx = nullptr;
    const llama_vocab*       vocab = nullptr;
    int                      n_ctx = 0;
    int                      n_batch = 512;
    int                      n_ctx_train = 0;
    int                      n_threads = 4;
    int                      n_threads_batch = 4;
    std::string              chat_template;  // empty -> ChatML fallback
    std::vector<llama_token> cached_tokens;  // exact tokens currently stored in KV cache seq 0
    std::atomic<bool>        cancel{false};
    std::mutex               gen_mutex;
};

std::mutex  g_state_mutex;
bool        g_backend_ready = false;
std::string g_last_error;
std::string g_backend_summary;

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

std::pair<int, int> detect_threads(int requested_threads) {
    const long online = sysconf(_SC_NPROCESSORS_ONLN);
    const long conf = sysconf(_SC_NPROCESSORS_CONF);
    const int total = std::max(1, static_cast<int>(std::max(online, conf)));

    int perf_cores = 0;
    std::vector<long long> freqs;
    freqs.reserve(static_cast<size_t>(std::min(total, 64)));
    long long max_freq = 0;
    long long min_freq = 0;

    for (int i = 0; i < std::min(total, 64); ++i) {
        char path[128];
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        std::ifstream f(path);
        long long freq = 0;
        if (f >> freq && freq > 0) {
            freqs.push_back(freq);
            max_freq = std::max(max_freq, freq);
            if (min_freq == 0 || freq < min_freq) min_freq = freq;
        }
    }

    if (!freqs.empty() && max_freq > 0) {
        if (min_freq > 0 && max_freq > min_freq + (min_freq / 10)) {
            const long long threshold = (max_freq * 65) / 100;
            for (long long fq : freqs) {
                if (fq >= threshold) ++perf_cores;
            }
        } else {
            perf_cores = static_cast<int>(freqs.size());
        }
    }

    if (perf_cores <= 0) {
        perf_cores = (total >= 8) ? std::min(6, total / 2) : std::max(1, total);
    }
    const int auto_decode = std::max(1, std::min(perf_cores, 8));
    const int decode_threads = (requested_threads > 0)
        ? std::max(1, std::min(requested_threads, 12))
        : auto_decode;
    const int batch_threads = std::max(decode_threads, std::min(total, 8));
    LOGI("CPU threads: total=%d perf=%d -> decode=%d batch=%d (req=%d)",
         total, perf_cores, decode_threads, batch_threads, requested_threads);
    return {decode_threads, batch_threads};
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

    std::string devs;
    const size_t count = ggml_backend_dev_count();
    for (size_t i = 0; i < count; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (!dev) continue;
        const char* name = ggml_backend_dev_name(dev);
        const char* desc = ggml_backend_dev_description(dev);
        if (!devs.empty()) devs += ", ";
        devs += (name ? name : "?");
        if (desc && desc[0] != '\0') {
            devs += " (";
            devs += desc;
            devs += ")";
        }
    }
    g_backend_summary = devs;
    LOGI("Registered ggml backends (%zu): %s", count, devs.c_str());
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

void read_messages(JNIEnv* env, jobjectArray jroles, jobjectArray jcontents,
                   std::vector<std::string>& roles, std::vector<std::string>& contents) {
    const jsize n_msgs = env->GetArrayLength(jroles);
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
        used_tmpl = "chatml";
        n = llama_chat_apply_template(used_tmpl, msgs.data(), msgs.size(), true,
                                      buf.data(), static_cast<int32_t>(buf.size()));
    }
    if (n < 0) return false;
    if (static_cast<size_t>(n) >= buf.size()) {
        buf.resize(static_cast<size_t>(n) + 1);
        n = llama_chat_apply_template(used_tmpl, msgs.data(), msgs.size(), true,
                                      buf.data(), static_cast<int32_t>(buf.size()));
        if (n < 0 || static_cast<size_t>(n) >= buf.size()) return false;
    }
    out.assign(buf.data(), static_cast<size_t>(n));
    return true;
}

bool build_fitting_tokens(const Engine* e,
                          const std::vector<std::string>& roles,
                          const std::vector<std::string>& contents,
                          int budget,
                          std::vector<llama_token>& tokens) {
    const bool has_system = roles[0] == "system";
    size_t first = has_system ? 1 : 0;
    for (;;) {
        std::string prompt;
        if (!render_prompt(e, roles, contents, has_system, first, prompt)) {
            set_error("Chat template could not be applied to this conversation.");
            return false;
        }
        tokens = tokenize(e->vocab, prompt);
        if (tokens.empty()) {
            set_error("Tokenization produced no tokens.");
            return false;
        }
        if (static_cast<int>(tokens.size()) <= budget) return true;

        const size_t remaining = roles.size() - first;
        if (remaining <= 1) {
            set_error("The message is longer than the model context window. Shorten it or raise "
                      "the context size in Settings.");
            return false;
        }
        ++first;
        while (roles.size() - first > 1 && roles[first] != "user") ++first;
    }
}

void reset_cache_locked(Engine* e) {
    llama_memory_clear(llama_get_memory(e->ctx), false);
    e->cached_tokens.clear();
}

// Reuses the longest matching KV-cache prefix and decodes only the missing suffix.
// Returns 0 on success, 1 if cancelled cleanly, or negative error code on decode failure.
int prefill_with_cache(Engine* e,
                       std::vector<llama_token>& tokens,
                       bool need_logits_on_last,
                       int chunk_limit) {
    const size_t max_common = std::min(e->cached_tokens.size(), tokens.size());
    size_t common = 0;
    while (common < max_common && e->cached_tokens[common] == tokens[common]) {
        ++common;
    }
    if (need_logits_on_last && !tokens.empty() && common >= tokens.size()) {
        common = tokens.size() - 1;
    }
    if (common == tokens.size()) {
        return 0;  // Entire prompt/draft is already cached in KV memory
    }

    llama_memory_t mem = llama_get_memory(e->ctx);
    if (common < e->cached_tokens.size()) {
        if (common == 0 || !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
            llama_memory_clear(mem, false);
            common = 0;
        }
        e->cached_tokens.resize(common);
    }

    const int step = std::max(1, std::min(e->n_batch, chunk_limit));
    for (size_t pos = common; pos < tokens.size();) {
        if (e->cancel.load(std::memory_order_relaxed)) {
            return 1;
        }
        const int n = static_cast<int>(
            std::min<size_t>(static_cast<size_t>(step), tokens.size() - pos));
        llama_batch batch = llama_batch_get_one(tokens.data() + pos, n);
        const int rc = llama_decode(e->ctx, batch);
        if (rc != 0) {
            if (pos == 0 || !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(pos), -1)) {
                reset_cache_locked(e);
            }
            if (e->cancel.load(std::memory_order_relaxed)) {
                return 1;
            }
            set_error("llama_decode failed during prompt processing (code " + std::to_string(rc) + ").");
            return -3;
        }
        e->cached_tokens.insert(e->cached_tokens.end(),
                                tokens.begin() + static_cast<ptrdiff_t>(pos),
                                tokens.begin() + static_cast<ptrdiff_t>(pos + n));
        pos += static_cast<size_t>(n);
    }
    return 0;
}

llama_sampler* build_sampler(const llama_vocab* vocab, float temp, float top_p, int top_k,
                             float min_p, float repeat_penalty, int seed) {
    llama_sampler_chain_params sp = llama_sampler_chain_default_params();
    sp.no_perf = true;
    llama_sampler* chain = llama_sampler_chain_init(sp);
    if (temp <= 0.0f) {
        if (repeat_penalty > 1.001f) {
            llama_sampler_chain_add(chain, llama_sampler_init_top_k(64));
            llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, 0.0f));
        }
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        // Filter candidates BEFORE penalties so penalties do not scan the entire vocabulary.
        if (top_k > 0)         llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
        if (top_p < 0.999f)    llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p, 1));
        if (min_p > 0.0f)      llama_sampler_chain_add(chain, llama_sampler_init_min_p(min_p, 1));
        if (repeat_penalty > 1.001f) {
            llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, 0.0f));
        }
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
        JNIEnv* env, jobject, jstring modelPath, jint nCtx, jint nThreads, jboolean /*useGpu*/,
        jboolean flashAttn) {
    ensure_backend(nullptr);
    const std::string path = jstr(env, modelPath);
    if (path.empty()) {
        set_error("Model path is empty.");
        return 0;
    }

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;  // CPU backend (portable across arm64 SoCs)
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

    const auto [decode_threads, batch_threads] = detect_threads(static_cast<int>(nThreads));
    e->n_threads = decode_threads;
    e->n_threads_batch = batch_threads;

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
        cp.n_threads = decode_threads;
        cp.n_threads_batch = batch_threads;
        cp.flash_attn_type = flashAttn ? LLAMA_FLASH_ATTN_TYPE_AUTO : LLAMA_FLASH_ATTN_TYPE_DISABLED;
        cp.no_perf = true;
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
    e->cached_tokens.reserve(static_cast<size_t>(e->n_ctx));
    LOGI("Loaded model: n_ctx=%d (train=%d) threads=%d batch_threads=%d flash_attn=%d template=%s",
         e->n_ctx, e->n_ctx_train, e->n_threads, e->n_threads_batch, flashAttn ? 1 : 0,
         e->chat_template.empty() ? "none(chatml)" : "embedded");
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT jint JNICALL
Java_com_example_engine_LlamaNativeBridge_nativePrefill(
        JNIEnv* env, jobject, jlong handle, jobjectArray jroles, jobjectArray jcontents) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e || !e->ctx || !jroles || !jcontents) return -1;

    std::lock_guard<std::mutex> gen_lock(e->gen_mutex);
    e->cancel.store(false);

    const jsize n_msgs = env->GetArrayLength(jroles);
    if (n_msgs <= 0 || n_msgs != env->GetArrayLength(jcontents)) return -1;

    std::vector<std::string> roles, contents;
    read_messages(env, jroles, jcontents, roles, contents);

    const int budget = std::max(32, e->n_ctx - 128);
    std::vector<llama_token> tokens;
    if (!build_fitting_tokens(e, roles, contents, budget, tokens)) {
        return -5;
    }

    // Small 64-token chunks keep typing latency instant when abort_cb cancels prefill.
    const int rc = prefill_with_cache(e, tokens, /*need_logits_on_last=*/false, 64);
    if (rc < 0) return rc;
    return static_cast<jint>(e->cached_tokens.size());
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
    read_messages(env, jroles, jcontents, roles, contents);

    jclass cb_cls = env->GetObjectClass(callback);
    jmethodID on_token = env->GetMethodID(cb_cls, "onToken", "([B)Z");
    if (!on_token) {
        env->ExceptionClear();
        set_error("Token callback is missing onToken(byte[]).");
        return -1;
    }

    const int max_new = std::max(1, std::min(static_cast<int>(maxNewTokens), e->n_ctx / 2));
    const int budget = e->n_ctx - max_new - 8;

    std::vector<llama_token> tokens;
    if (!build_fitting_tokens(e, roles, contents, budget, tokens)) {
        return -2;
    }

    // ---- prefill (reuses cached KV prefix from previous turns and live typing drafts) ----
    const int prefill_rc = prefill_with_cache(e, tokens, /*need_logits_on_last=*/true, e->n_batch);
    if (prefill_rc == 1) return 0;
    if (prefill_rc < 0) return prefill_rc;

    // ---- generate ----
    llama_sampler* smpl = build_sampler(e->vocab, temperature, topP, topK, minP, repeatPenalty, seed);
    std::string pending;
    char piece[256];
    int generated = 0;
    int result = 0;

    for (int i = 0; i < max_new; ++i) {
        if (e->cancel.load(std::memory_order_relaxed)) break;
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

        if (static_cast<int>(e->cached_tokens.size()) + 1 >= e->n_ctx) {
            break;
        }

        llama_batch next = llama_batch_get_one(&id, 1);
        const int rc = llama_decode(e->ctx, next);
        if (rc != 0) {
            llama_memory_t mem = llama_get_memory(e->ctx);
            const size_t pos = e->cached_tokens.size();
            if (pos == 0 || !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(pos), -1)) {
                reset_cache_locked(e);
            }
            if (!e->cancel.load(std::memory_order_relaxed)) {
                set_error("llama_decode failed during generation (code " + std::to_string(rc) + ").");
                result = -4;
            }
            break;
        }
        e->cached_tokens.push_back(id);
    }

    llama_sampler_free(smpl);
    return result < 0 ? result : generated;
}

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeResetCache(JNIEnv*, jobject, jlong handle) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e || !e->ctx) return;
    e->cancel.store(true);
    std::lock_guard<std::mutex> lock(e->gen_mutex);
    reset_cache_locked(e);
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
    std::snprintf(out, sizeof(out), "%s\t%llu\t%llu\t%d\t%d\t%d\t%d\t%d", desc,
                  static_cast<unsigned long long>(llama_model_size(e->model)),
                  static_cast<unsigned long long>(llama_model_n_params(e->model)),
                  e->n_ctx_train, e->n_ctx, e->chat_template.empty() ? 0 : 1,
                  e->n_threads, e->n_threads_batch);
    return env->NewStringUTF(out);
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeSystemInfo(JNIEnv* env, jobject) {
    ensure_backend(nullptr);
    std::string copy;
    {
        std::lock_guard<std::mutex> lock(g_state_mutex);
        copy = g_backend_summary;
    }
    const char* s = llama_print_system_info();
    if (s && s[0] != '\0') {
        if (!copy.empty()) copy += " | ";
        copy += s;
    }
    return env->NewStringUTF(copy.c_str());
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
