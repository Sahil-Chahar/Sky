// Sky · real on-device inference through llama.cpp (core C API only; no `common` lib).
//
// Kotlin peer: com.example.engine.LlamaNativeBridge
//   nativeInitBackend(nativeLibDir)                        -> loads ggml CPU backend variants
//   nativeLoadModel(path, nCtx, nThreads, gpu, flashAttn)  -> opaque handle (0 on failure)
//   nativePrefill(handle, roles, contents)                 -> incrementally caches draft prompt tokens
//   nativeGenerate(handle, roles, contents, ...)           -> streams UTF-8 byte chunks into callback
//   nativeResetCache(handle)                               -> clears KV cache & cached token prefix
//   nativeCancelCompletion / nativeFreeModel / nativeModelInfo / nativeSystemInfo / nativeLastError

#include <jni.h>
#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <exception>
#include <limits>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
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
    int                      max_new = 512;   // last requested reply length (PERF-S4)
    bool                     use_gpu_requested = false;
    std::atomic<bool>        used_embedded_template{false};
    std::string              chat_template;   // empty -> ChatML fallback
    std::string              trim_anchor;     // where history was last cut (PERF-S4)
    std::vector<llama_token> cached_tokens;   // exact tokens currently stored in KV cache seq 0
    std::atomic<bool>        cancel{false};
    std::mutex               gen_mutex;

    ~Engine() {
        if (ctx) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model) {
            llama_model_free(model);
            model = nullptr;
        }
    }
};

// Refcounted handle registry prevents use-after-free when nativeFreeModel races with
// nativeModelInfo / nativeCancelCompletion / nativeResetCache / nativePrefill / nativeGenerate
// (N1+E1+S15, VC1).
std::mutex g_engines_mutex;
std::unordered_map<jlong, std::shared_ptr<Engine>> g_engines;
jlong g_next_handle = 1;

jlong register_engine(std::shared_ptr<Engine> engine) {
    std::lock_guard<std::mutex> lock(g_engines_mutex);
    jlong id = g_next_handle++;
    if (id <= 0) {
        g_next_handle = 2;
        id = 1;
    }
    while (g_engines.find(id) != g_engines.end()) {
        id = g_next_handle++;
        if (id <= 0) {
            g_next_handle = 2;
            id = 1;
        }
    }
    g_engines.emplace(id, std::move(engine));
    return id;
}

std::shared_ptr<Engine> lookup_engine(jlong handle) {
    if (handle <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_engines_mutex);
    auto it = g_engines.find(handle);
    return it != g_engines.end() ? it->second : nullptr;
}

std::shared_ptr<Engine> remove_engine(jlong handle) {
    if (handle <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_engines_mutex);
    auto it = g_engines.find(handle);
    if (it == g_engines.end()) return nullptr;
    auto eng = std::move(it->second);
    g_engines.erase(it);
    return eng;
}

std::mutex  g_state_mutex;
bool        g_llama_init_done = false;
bool        g_backends_dir_loaded = false;
std::string g_last_error;
std::string g_backend_summary;

void set_error(const std::string& msg) {
    {
        std::lock_guard<std::mutex> lock(g_state_mutex);
        g_last_error = msg;
    }
    LOGE("%s", msg.c_str());
}

void clear_error() {
    std::lock_guard<std::mutex> lock(g_state_mutex);
    g_last_error.clear();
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

// PERF-S2: Same rule as llama.cpp's Android example: 2..4 threads on Auto, leaving cores for UI.
std::pair<int, int> detect_threads(int requested_threads) {
    const int total = std::max(1, static_cast<int>(sysconf(_SC_NPROCESSORS_ONLN)));
    const int n = requested_threads > 0
        ? std::max(1, std::min(requested_threads, 12))
        : std::max(2, std::min(4, total - 2));
    LOGI("CPU threads: total=%d -> %d (req=%d)", total, n, requested_threads);
    return {n, n};
}

// N6+E3: Track dynamic backend dir loading separately so an early call with nullptr never
// permanently locks out ggml_backend_load_all_from_path().
void ensure_backend(const char* native_lib_dir) {
    std::lock_guard<std::mutex> lock(g_state_mutex);
    const bool has_dir = (native_lib_dir && native_lib_dir[0] != '\0');
    if (g_llama_init_done && (!has_dir || g_backends_dir_loaded)) return;

    llama_log_set(log_cb, nullptr);
    if (has_dir && !g_backends_dir_loaded) {
        LOGI("Loading ggml backends from %s", native_lib_dir);
        ggml_backend_load_all_from_path(native_lib_dir);
        g_backends_dir_loaded = true;
    }
    if (!g_llama_init_done) {
        llama_backend_init();
        g_llama_init_done = true;
    }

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
}

bool abort_cb(void* data) {
    auto* e = static_cast<Engine*>(data);
    return e && e->cancel.load(std::memory_order_relaxed);
}

// Decode JNI Modified UTF-8 into standard UTF-8 (handles embedded U+0000 and surrogate pairs, N14).
std::string mutf8_to_utf8(const char* s, size_t len) {
    std::string out;
    out.reserve(len);
    size_t i = 0;
    auto append_cp = [&](uint32_t cp) {
        if (cp <= 0x7Fu) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FFu) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp <= 0xFFFFu) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp <= 0x10FFFFu) {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    };
    while (i < len) {
        const uint8_t b0 = static_cast<uint8_t>(s[i]);
        if (b0 == 0xC0u && i + 1 < len && static_cast<uint8_t>(s[i + 1]) == 0x80u) {
            out.push_back('\0');
            i += 2;
        } else if (b0 == 0xEDu && i + 5 < len &&
                   (static_cast<uint8_t>(s[i + 1]) & 0xF0u) == 0xA0u &&
                   static_cast<uint8_t>(s[i + 2]) >= 0x80u &&
                   static_cast<uint8_t>(s[i + 3]) == 0xEDu &&
                   (static_cast<uint8_t>(s[i + 4]) & 0xF0u) == 0xB0u &&
                   static_cast<uint8_t>(s[i + 5]) >= 0x80u) {
            const uint32_t hi = 0xD800u |
                ((static_cast<uint32_t>(s[i + 1]) & 0x0Fu) << 6) |
                (static_cast<uint32_t>(s[i + 2]) & 0x3Fu);
            const uint32_t lo = 0xDC00u |
                ((static_cast<uint32_t>(s[i + 4]) & 0x0Fu) << 6) |
                (static_cast<uint32_t>(s[i + 5]) & 0x3Fu);
            const uint32_t cp = 0x10000u + (((hi - 0xD800u) << 10) | (lo - 0xDC00u));
            append_cp(cp);
            i += 6;
        } else {
            out.push_back(static_cast<char>(b0));
            ++i;
        }
    }
    return out;
}

// Convert arbitrary UTF-8 bytes into valid Modified UTF-8 so NewStringUTF never aborts CheckJNI (N15).
std::string utf8_to_mutf8(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    auto emit_replacement = [&]() {
        out.push_back(static_cast<char>(0xEF));
        out.push_back(static_cast<char>(0xBF));
        out.push_back(static_cast<char>(0xBD));
    };
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const uint8_t b0 = static_cast<uint8_t>(s[i]);
        if (b0 == 0x00u) {
            out.push_back(static_cast<char>(0xC0));
            out.push_back(static_cast<char>(0x80));
            ++i;
        } else if (b0 < 0x80u) {
            out.push_back(static_cast<char>(b0));
            ++i;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1 < n) {
            const uint8_t b1 = static_cast<uint8_t>(s[i + 1]);
            if (b0 >= 0xC2u && (b1 & 0xC0u) == 0x80u) {
                out.push_back(static_cast<char>(b0));
                out.push_back(static_cast<char>(b1));
                i += 2;
            } else {
                emit_replacement();
                ++i;
            }
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2 < n) {
            const uint8_t b1 = static_cast<uint8_t>(s[i + 1]);
            const uint8_t b2 = static_cast<uint8_t>(s[i + 2]);
            const uint32_t cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
            if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u &&
                cp >= 0x800u && !(cp >= 0xD800u && cp <= 0xDFFFu)) {
                out.push_back(static_cast<char>(b0));
                out.push_back(static_cast<char>(b1));
                out.push_back(static_cast<char>(b2));
                i += 3;
            } else {
                emit_replacement();
                ++i;
            }
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3 < n) {
            const uint8_t b1 = static_cast<uint8_t>(s[i + 1]);
            const uint8_t b2 = static_cast<uint8_t>(s[i + 2]);
            const uint8_t b3 = static_cast<uint8_t>(s[i + 3]);
            const uint32_t cp = ((b0 & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) |
                                ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
            if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u && (b3 & 0xC0u) == 0x80u &&
                cp >= 0x10000u && cp <= 0x10FFFFu) {
                const uint32_t u = cp - 0x10000u;
                const uint32_t hi = 0xD800u | (u >> 10);
                const uint32_t lo = 0xDC00u | (u & 0x3FFu);
                out.push_back(static_cast<char>(0xE0u | (hi >> 12)));
                out.push_back(static_cast<char>(0x80u | ((hi >> 6) & 0x3Fu)));
                out.push_back(static_cast<char>(0x80u | (hi & 0x3Fu)));
                out.push_back(static_cast<char>(0xE0u | (lo >> 12)));
                out.push_back(static_cast<char>(0x80u | ((lo >> 6) & 0x3Fu)));
                out.push_back(static_cast<char>(0x80u | (lo & 0x3Fu)));
                i += 4;
            } else {
                emit_replacement();
                ++i;
            }
        } else {
            emit_replacement();
            ++i;
        }
    }
    return out;
}

jstring safe_new_jstring(JNIEnv* env, const std::string& utf8) {
    const std::string mutf8 = utf8_to_mutf8(utf8);
    return env->NewStringUTF(mutf8.c_str());
}

// Returns false if JNI GetStringUTFChars failed (e.g., OOM) so callers abort cleanly (N14).
bool jstr(JNIEnv* env, jstring s, std::string& out) {
    out.clear();
    if (!s) return true;
    const char* c = env->GetStringUTFChars(s, nullptr);
    if (!c) return false;
    struct ReleaseGuard {
        JNIEnv* env;
        jstring s;
        const char* c;
        ~ReleaseGuard() { env->ReleaseStringUTFChars(s, c); }
    } guard{env, s, c};
    out = mutf8_to_utf8(c, std::strlen(c));
    return true;
}

// N7: Neutralize chat-template / control-token markers inside message contents before
// llama_chat_apply_template so untrusted user text, memories, or screen context cannot forge
// turn boundaries when tokenized with parse_special=true.
std::string sanitize_special_markers(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    const char zwsp[] = "\xE2\x80\x8B";
    auto starts_with = [&](size_t pos, const char* pat, size_t plen) {
        return pos + plen <= s.size() && std::memcmp(s.data() + pos, pat, plen) == 0;
    };
    for (size_t i = 0; i < s.size();) {
        if (starts_with(i, "<|", 2)) {
            out.push_back('<'); out.append(zwsp, 3); out.push_back('|'); i += 2;
        } else if (starts_with(i, "|>", 2)) {
            out.push_back('|'); out.append(zwsp, 3); out.push_back('>'); i += 2;
        } else if (starts_with(i, "</s>", 4)) {
            out.append("</", 2); out.append(zwsp, 3); out.append("s>", 2); i += 4;
        } else if (starts_with(i, "<s>", 3)) {
            out.push_back('<'); out.append(zwsp, 3); out.append("s>", 2); i += 3;
        } else if (starts_with(i, "[INST]", 6)) {
            out.push_back('['); out.append(zwsp, 3); out.append("INST]", 5); i += 6;
        } else if (starts_with(i, "[/INST]", 7)) {
            out.append("[/", 2); out.append(zwsp, 3); out.append("INST]", 5); i += 7;
        } else if (starts_with(i, "<start_of_turn>", 15)) {
            out.push_back('<'); out.append(zwsp, 3); out.append("start_of_turn>", 14); i += 15;
        } else if (starts_with(i, "<end_of_turn>", 13)) {
            out.push_back('<'); out.append(zwsp, 3); out.append("end_of_turn>", 12); i += 13;
        } else if (starts_with(i, "<think>", 7)) {
            out.push_back('<'); out.append(zwsp, 3); out.append("think>", 6); i += 7;
        } else if (starts_with(i, "</think>", 8)) {
            out.append("</", 2); out.append(zwsp, 3); out.append("think>", 6); i += 8;
        } else {
            out.push_back(s[i]);
            ++i;
        }
    }
    return out;
}

bool read_messages(JNIEnv* env, jobjectArray jroles, jobjectArray jcontents,
                   std::vector<std::string>& roles, std::vector<std::string>& contents) {
    const jsize n_msgs = env->GetArrayLength(jroles);
    if (env->ExceptionCheck()) return false;
    roles.reserve(static_cast<size_t>(n_msgs));
    contents.reserve(static_cast<size_t>(n_msgs));
    for (jsize i = 0; i < n_msgs; ++i) {
        auto r = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        auto c = static_cast<jstring>(env->GetObjectArrayElement(jcontents, i));
        struct LocalRefGuard {
            JNIEnv* env;
            jstring r;
            jstring c;
            ~LocalRefGuard() {
                if (r) env->DeleteLocalRef(r);
                if (c) env->DeleteLocalRef(c);
            }
        } guard{env, r, c};

        if (env->ExceptionCheck()) return false;
        std::string role_s, content_s;
        if (!jstr(env, r, role_s) || !jstr(env, c, content_s)) return false;
        if (role_s != "system" && role_s != "user" && role_s != "assistant") {
            role_s = "user";
        }
        roles.push_back(std::move(role_s));
        contents.push_back(sanitize_special_markers(content_s));
    }
    return true;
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

// N23: Guard size_t->int32_t and INT32_MIN negation overflow.
std::vector<llama_token> tokenize(const llama_vocab* vocab, const std::string& text) {
    if (text.empty() || text.size() > static_cast<size_t>(std::numeric_limits<int32_t>::max())) {
        return {};
    }
    const int32_t len = static_cast<int32_t>(text.size());
    const int32_t raw_n = llama_tokenize(vocab, text.c_str(), len,
                                         nullptr, 0, /*add_special=*/true, /*parse_special=*/true);
    if (raw_n == std::numeric_limits<int32_t>::min() || raw_n >= 0) {
        return {};
    }
    const int32_t n = -raw_n;
    if (n <= 0) return {};
    std::vector<llama_token> toks(static_cast<size_t>(n));
    const int32_t got = llama_tokenize(vocab, text.c_str(), len, toks.data(), n, true, true);
    if (got < 0 || got > n) return {};
    toks.resize(static_cast<size_t>(got));
    const llama_token bos = llama_vocab_bos(vocab);
    if (toks.size() > 1 && bos >= 0 && toks[0] == bos && toks[1] == bos) {
        toks.erase(toks.begin());
    }
    return toks;
}

// Render messages [first..] (plus an optional leading system message) with the model template.
bool render_prompt(Engine* e,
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

    const size_t init_cap = std::min<size_t>(
        total_chars > (static_cast<size_t>(std::numeric_limits<int32_t>::max()) - 1024) / 2
            ? static_cast<size_t>(std::numeric_limits<int32_t>::max()) / 2
            : total_chars * 2 + 1024,
        static_cast<size_t>(16 * 1024 * 1024));
    const char* tmpl = e->chat_template.empty() ? nullptr : e->chat_template.c_str();
    std::vector<char> buf(init_cap);
    int32_t n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true,
                                          buf.data(), static_cast<int32_t>(buf.size()));
    const char* used_tmpl = tmpl;
    bool used_embedded = (tmpl != nullptr);
    if (n < 0) {
        used_tmpl = "chatml";
        used_embedded = false;
        n = llama_chat_apply_template(used_tmpl, msgs.data(), msgs.size(), true,
                                      buf.data(), static_cast<int32_t>(buf.size()));
    }
    if (n < 0) return false;
    if (static_cast<size_t>(n) >= buf.size()) {
        const size_t need = static_cast<size_t>(n) + 1;
        if (need > static_cast<size_t>(std::numeric_limits<int32_t>::max())) return false;
        buf.resize(need);
        n = llama_chat_apply_template(used_tmpl, msgs.data(), msgs.size(), true,
                                      buf.data(), static_cast<int32_t>(buf.size()));
        if (n < 0 || static_cast<size_t>(n) >= buf.size()) return false;
    }
    e->used_embedded_template = used_embedded;  // N16: accurately track fallback vs embedded
    out.assign(buf.data(), static_cast<size_t>(n));
    return true;
}

int history_budget(const Engine* e) {
    const int max_new = std::max(1, std::min(e->max_new, e->n_ctx / 2));
    return std::max(32, e->n_ctx - max_new - 8);
}

// Truncate UTF-8 safely without splitting a multibyte codepoint (N17).
std::string truncate_utf8(const std::string& s, size_t max_bytes) {
    if (s.size() <= max_bytes) return s;
    return s.substr(0, utf8_complete_prefix(s.substr(0, max_bytes)));
}

// PERF-S4 + N17: Reuse trim_anchor so KV cache prefix stays valid across turns, cut deeper when
// full, and shrink an oversized system message (memories/screen context) if n_ctx is small.
bool build_fitting_tokens(Engine* e,
                          const std::vector<std::string>& roles,
                          std::vector<std::string>& contents,
                          int budget,
                          std::vector<llama_token>& tokens) {
    const bool has_system = roles[0] == "system";
    const size_t start = has_system ? 1 : 0;

    size_t first = start;
    if (!e->trim_anchor.empty()) {
        for (size_t i = start + 1; i < roles.size(); ++i) {
            if (roles[i] == "user" && contents[i - 1] + '\x1f' + contents[i] == e->trim_anchor) {
                first = i;
                break;
            }
        }
    }

    bool trimmed = false;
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
        const int n = static_cast<int>(tokens.size());
        if (n <= (trimmed ? budget * 3 / 4 : budget)) break;
        if (roles.size() - first <= 1) {
            if (n <= budget) break;
            // N17: If a huge system prompt (memories + screen context) caused overflow, shrink it.
            if (has_system && contents[0].size() > 160) {
                contents[0] = truncate_utf8(contents[0], contents[0].size() / 2);
                trimmed = true;
                continue;
            }
            set_error("The message is longer than the model context window. Shorten it or raise "
                      "the context size in Settings.");
            return false;
        }
        trimmed = true;
        ++first;
        while (roles.size() - first > 1 && roles[first] != "user") ++first;
    }
    if (trimmed && first > start && first < roles.size()) {
        e->trim_anchor = contents[first - 1] + '\x1f' + contents[first];
    }
    return true;
}

void reset_cache_locked(Engine* e) {
    if (e->ctx) {
        llama_memory_clear(llama_get_memory(e->ctx), false);
    }
    e->cached_tokens.clear();
    e->trim_anchor.clear();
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
        return 0;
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

// N18: Sanitize float params with std::isfinite, check sampler init, apply top_k -> penalties ->
// top_p -> min_p -> temp -> dist so penalties aren't nullified by top_p/min_p collapsing to 1 token.
llama_sampler* build_sampler(const llama_vocab* vocab,
                             const std::vector<llama_token>& prompt_tokens,
                             float temp, float top_p, int top_k,
                             float min_p, float repeat_penalty, int seed) {
    const float safe_temp = std::isfinite(temp) ? std::max(0.0f, temp) : 0.7f;
    const float safe_top_p = std::isfinite(top_p) ? std::clamp(top_p, 0.0f, 1.0f) : 0.95f;
    const float safe_min_p = std::isfinite(min_p) ? std::clamp(min_p, 0.0f, 1.0f) : 0.0f;
    const float safe_repeat = std::isfinite(repeat_penalty) ? std::max(1.0f, repeat_penalty) : 1.0f;

    llama_sampler_chain_params sp = llama_sampler_chain_default_params();
    sp.no_perf = true;
    llama_sampler* chain = llama_sampler_chain_init(sp);
    if (!chain) return nullptr;

    if (safe_temp <= 0.0f) {
        if (safe_repeat > 1.001f) {
            llama_sampler_chain_add(chain, llama_sampler_init_top_k(64));
            llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                llama_vocab_n_tokens(vocab), 64, safe_repeat, 0.0f, 0.0f));
        }
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        if (top_k > 0)         llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
        if (safe_repeat > 1.001f) {
            llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                llama_vocab_n_tokens(vocab), 64, safe_repeat, 0.0f, 0.0f));
        }
        if (safe_top_p < 0.999f) llama_sampler_chain_add(chain, llama_sampler_init_top_p(safe_top_p, 1));
        if (safe_min_p > 0.0f)   llama_sampler_chain_add(chain, llama_sampler_init_min_p(safe_min_p, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(safe_temp));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(
            seed < 0 ? LLAMA_DEFAULT_SEED : static_cast<uint32_t>(seed)));
    }

    // Seed repetition penalty history with the tail of the prompt tokens.
    if (safe_repeat > 1.001f && !prompt_tokens.empty()) {
        const size_t window = std::min<size_t>(64, prompt_tokens.size());
        const size_t start = prompt_tokens.size() - window;
        for (size_t i = start; i < prompt_tokens.size(); ++i) {
            llama_sampler_accept(chain, prompt_tokens[i]);
        }
    }
    return chain;
}

// Delivers `bytes` to Kotlin. Sets `out_error = true` if JNI allocation/callback throws (N24).
bool emit(JNIEnv* env, jobject callback, jmethodID mid, const char* data, size_t len, bool& out_error) {
    if (len == 0) return true;
    if (len > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        set_error("Token chunk exceeds JNI byte array limit.");
        out_error = true;
        return false;
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
    if (!arr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        set_error("Out of memory allocating token byte array.");
        out_error = true;
        return false;
    }
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(data));
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(arr);
        env->ExceptionClear();
        set_error("Failed copying token bytes to JNI array.");
        out_error = true;
        return false;
    }
    const jboolean keep_going = env->CallBooleanMethod(callback, mid, arr);
    env->DeleteLocalRef(arr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        out_error = true;
        return false;
    }
    return keep_going == JNI_TRUE;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeInitBackend(JNIEnv* env, jobject, jstring nativeLibDir) {
    try {
        std::string dir;
        if (!jstr(env, nativeLibDir, dir)) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            set_error("Failed reading native library directory string.");
            return;
        }
        ensure_backend(dir.empty() ? nullptr : dir.c_str());
    } catch (const std::exception& ex) {
        set_error(std::string("nativeInitBackend exception: ") + ex.what());
    } catch (...) {
        set_error("nativeInitBackend unknown exception.");
    }
}

JNIEXPORT jlong JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeLoadModel(
        JNIEnv* env, jobject, jstring modelPath, jint nCtx, jint nThreads, jboolean useGpu,
        jboolean flashAttn) {
    try {
        ensure_backend(nullptr);
        std::string path;
        if (!jstr(env, modelPath, path)) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            set_error("Out of memory reading model path.");
            return 0;
        }
        if (path.empty()) {
            set_error("Model path is empty.");
            return 0;
        }

        if (useGpu) {
            LOGW("GPU offload requested, but this build ships CPU ggml backends only (n_gpu_layers=0).");
        }
        llama_model_params mp = llama_model_default_params();
        mp.n_gpu_layers = 0;  // CPU backend (portable across arm64 SoCs)
        llama_model* model = llama_model_load_from_file(path.c_str(), mp);
        if (!model) {
            set_error("llama.cpp could not load this GGUF (corrupt/incomplete download, unsupported "
                      "architecture, or not enough free RAM).");
            return 0;
        }

        auto e = std::make_shared<Engine>();
        e->model = model;
        e->vocab = llama_model_get_vocab(model);
        e->n_ctx_train = llama_model_n_ctx_train(model);
        e->use_gpu_requested = (useGpu == JNI_TRUE);
        if (const char* t = llama_model_chat_template(model, nullptr)) {
            e->chat_template = t;
            e->used_embedded_template = true;
        }

        int want_ctx = nCtx > 0 ? nCtx : 2048;
        if (e->n_ctx_train > 0) want_ctx = std::min(want_ctx, e->n_ctx_train);
        want_ctx = std::max(want_ctx, 256);

        const auto [decode_threads, batch_threads] = detect_threads(static_cast<int>(nThreads));
        e->n_threads = decode_threads;
        e->n_threads_batch = batch_threads;

        // N25: Never retry a larger ctx (512) when want_ctx < 512.
        const int candidates[] = {
            want_ctx,
            std::min(want_ctx, 2048),
            std::min(want_ctx, 1024),
            std::min(want_ctx, 512)
        };
        llama_context* ctx = nullptr;
        int last_tried = 0;
        for (int c : candidates) {
            if (c <= 0 || c == last_tried) continue;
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
            cp.abort_callback_data = e.get();
            ctx = llama_init_from_model(model, cp);
            if (ctx) {
                e->n_batch = static_cast<int>(cp.n_batch);
                break;
            }
            LOGW("Context allocation failed at n_ctx=%d, retrying smaller", c);
        }
        if (!ctx) {
            set_error("Not enough memory to create the inference context. Pick a smaller model/quant "
                      "or lower the context size.");
            return 0;
        }
        e->ctx = ctx;
        e->n_ctx = static_cast<int>(llama_n_ctx(ctx));
        e->cached_tokens.reserve(static_cast<size_t>(e->n_ctx));
        clear_error();
        LOGI("Loaded model: n_ctx=%d (train=%d) threads=%d batch_threads=%d flash_attn=%d template=%s",
             e->n_ctx, e->n_ctx_train, e->n_threads, e->n_threads_batch, flashAttn ? 1 : 0,
             e->chat_template.empty() ? "none(chatml)" : "embedded");
        return register_engine(std::move(e));
    } catch (const std::exception& ex) {
        set_error(std::string("nativeLoadModel exception: ") + ex.what());
        return 0;
    } catch (...) {
        set_error("nativeLoadModel unknown exception.");
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_com_example_engine_LlamaNativeBridge_nativePrefill(
        JNIEnv* env, jobject, jlong handle, jobjectArray jroles, jobjectArray jcontents) {
    try {
        auto e = lookup_engine(handle);
        if (!e || !e->ctx || !jroles || !jcontents) {
            set_error("nativePrefill: invalid engine handle or null messages.");
            return -1;
        }

        std::lock_guard<std::mutex> gen_lock(e->gen_mutex);
        // N10: Do not wipe a pending cancel signal inside prefill; stale queued prefills bail out.
        if (e->cancel.load(std::memory_order_relaxed)) {
            return 0;
        }

        const jsize n_msgs = env->GetArrayLength(jroles);
        if (n_msgs <= 0 || n_msgs != env->GetArrayLength(jcontents)) {
            set_error("nativePrefill: message roles/contents length mismatch.");
            return -1;
        }

        std::vector<std::string> roles, contents;
        if (!read_messages(env, jroles, jcontents, roles, contents)) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            set_error("nativePrefill: failed reading message strings.");
            return -1;
        }

        const int budget = history_budget(e.get());  // PERF-S4
        std::vector<llama_token> tokens;
        if (!build_fitting_tokens(e.get(), roles, contents, budget, tokens)) {
            return -5;
        }

        // Small 64-token chunks keep typing latency instant when abort_cb cancels prefill.
        const int rc = prefill_with_cache(e.get(), tokens, /*need_logits_on_last=*/false, 64);
        if (rc == 1) return 0;  // N26: cancelled cleanly
        if (rc < 0) return rc;
        clear_error();
        return static_cast<jint>(e->cached_tokens.size());
    } catch (const std::exception& ex) {
        set_error(std::string("nativePrefill exception: ") + ex.what());
        return -1;
    } catch (...) {
        set_error("nativePrefill unknown exception.");
        return -1;
    }
}

JNIEXPORT jint JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeGenerate(
        JNIEnv* env, jobject, jlong handle,
        jobjectArray jroles, jobjectArray jcontents,
        jint maxNewTokens, jfloat temperature, jfloat topP, jint topK, jfloat minP,
        jfloat repeatPenalty, jint seed, jobject callback) {
    try {
        auto e = lookup_engine(handle);
        if (!e || !e->ctx || !callback || !jroles || !jcontents) {
            set_error("nativeGenerate: invalid handle, callback, or null messages.");
            return -1;
        }

        std::lock_guard<std::mutex> gen_lock(e->gen_mutex);
        e->cancel.store(false);

        const jsize n_msgs = env->GetArrayLength(jroles);
        if (n_msgs <= 0 || n_msgs != env->GetArrayLength(jcontents)) {
            set_error("nativeGenerate: message roles/contents length mismatch.");
            return -1;
        }
        std::vector<std::string> roles, contents;
        if (!read_messages(env, jroles, jcontents, roles, contents)) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            set_error("nativeGenerate: failed reading message strings.");
            return -1;
        }

        jclass cb_cls = env->GetObjectClass(callback);
        if (!cb_cls || env->ExceptionCheck()) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            set_error("Token callback class lookup failed.");
            return -1;
        }
        jmethodID on_token = env->GetMethodID(cb_cls, "onToken", "([B)Z");
        env->DeleteLocalRef(cb_cls);
        if (!on_token) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            set_error("Token callback is missing onToken(byte[]).");
            return -1;
        }

        const int max_new = std::max(1, std::min(static_cast<int>(maxNewTokens), e->n_ctx / 2));
        e->max_new = max_new;                        // PERF-S4
        const int budget = history_budget(e.get());  // PERF-S4

        std::vector<llama_token> tokens;
        if (!build_fitting_tokens(e.get(), roles, contents, budget, tokens)) {
            return -2;
        }

        // ---- prefill (reuses cached KV prefix from previous turns and live typing drafts) ----
        const int prefill_rc = prefill_with_cache(e.get(), tokens, /*need_logits_on_last=*/true, e->n_batch);
        if (prefill_rc == 1) return 0;
        if (prefill_rc < 0) return prefill_rc;

        // ---- generate ----
        llama_sampler* smpl = build_sampler(e->vocab, tokens, temperature, topP, topK, minP, repeatPenalty, seed);
        if (!smpl) {
            set_error("Failed to initialize token sampler.");
            return -6;
        }
        struct SamplerGuard {
            llama_sampler* s;
            ~SamplerGuard() { llama_sampler_free(s); }
        } smpl_guard{smpl};

        std::string pending;
        char piece[256];
        int generated = 0;
        int result = 0;
        bool emit_error = false;

        for (int i = 0; i < max_new; ++i) {
            if (e->cancel.load(std::memory_order_relaxed)) break;
            llama_token id = llama_sampler_sample(smpl, e->ctx, -1);
            if (llama_vocab_is_eog(e->vocab, id)) break;

            // N22: Decode normally first; only emit special tokens if they are <think>/</think> tags.
            int n = llama_token_to_piece(e->vocab, id, piece, sizeof(piece), 0, /*special=*/false);
            if (n == 0) {
                int sn = llama_token_to_piece(e->vocab, id, piece, sizeof(piece), 0, /*special=*/true);
                if (sn > 0) {
                    const std::string_view sv(piece, static_cast<size_t>(sn));
                    if (sv == "<think>" || sv == "</think>") {
                        pending.append(sv.data(), sv.size());
                    }
                }
            } else if (n < 0 && n != std::numeric_limits<int>::min()) {
                std::vector<char> big(static_cast<size_t>(-n));
                n = llama_token_to_piece(e->vocab, id, big.data(), static_cast<int32_t>(big.size()), 0, false);
                if (n > 0) pending.append(big.data(), static_cast<size_t>(n));
            } else if (n > 0) {
                pending.append(piece, static_cast<size_t>(n));
            }
            ++generated;

            const size_t cut = utf8_complete_prefix(pending);
            if (cut > 0) {
                const bool keep = emit(env, callback, on_token, pending.data(), cut, emit_error);
                pending.erase(0, cut);
                if (emit_error) {
                    result = -7;
                    break;
                }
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
                    reset_cache_locked(e.get());
                }
                if (!e->cancel.load(std::memory_order_relaxed)) {
                    set_error("llama_decode failed during generation (code " + std::to_string(rc) + ").");
                    result = -4;
                }
                break;
            }
            e->cached_tokens.push_back(id);
        }

        // N22: Flush any trailing incomplete UTF-8 bytes at end of stream if not errored/cancelled.
        if (!pending.empty() && result == 0 && !e->cancel.load(std::memory_order_relaxed)) {
            emit(env, callback, on_token, pending.data(), pending.size(), emit_error);
            if (emit_error) result = -7;
        }

        if (result == 0) clear_error();
        return result < 0 ? result : generated;
    } catch (const std::exception& ex) {
        set_error(std::string("nativeGenerate exception: ") + ex.what());
        return -1;
    } catch (...) {
        set_error("nativeGenerate unknown exception.");
        return -1;
    }
}

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeResetCache(JNIEnv*, jobject, jlong handle) {
    try {
        auto e = lookup_engine(handle);
        if (!e || !e->ctx) return;
        e->cancel.store(true);
        std::lock_guard<std::mutex> lock(e->gen_mutex);
        reset_cache_locked(e.get());
    } catch (const std::exception& ex) {
        set_error(std::string("nativeResetCache exception: ") + ex.what());
    } catch (...) {
        set_error("nativeResetCache unknown exception.");
    }
}

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeCancelCompletion(JNIEnv*, jobject, jlong handle) {
    try {
        auto e = lookup_engine(handle);
        if (e) e->cancel.store(true);
    } catch (...) {
        // never let exceptions cross JNI
    }
}

JNIEXPORT void JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeFreeModel(JNIEnv*, jobject, jlong handle) {
    try {
        auto e = remove_engine(handle);
        if (!e) return;
        e->cancel.store(true);
        // Wait for any active generation/prefill to release gen_mutex before refcount drops.
        std::lock_guard<std::mutex> lock(e->gen_mutex);
    } catch (const std::exception& ex) {
        set_error(std::string("nativeFreeModel exception: ") + ex.what());
    } catch (...) {
        set_error("nativeFreeModel unknown exception.");
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeModelInfo(JNIEnv* env, jobject, jlong handle) {
    try {
        auto e = lookup_engine(handle);
        if (!e || !e->model) return safe_new_jstring(env, "");
        char desc[256] = {0};
        llama_model_desc(e->model, desc, sizeof(desc));
        char out[512];
        std::snprintf(out, sizeof(out), "%s\t%llu\t%llu\t%d\t%d\t%d\t%d\t%d", desc,
                      static_cast<unsigned long long>(llama_model_size(e->model)),
                      static_cast<unsigned long long>(llama_model_n_params(e->model)),
                      e->n_ctx_train, e->n_ctx, e->used_embedded_template ? 1 : 0,
                      e->n_threads, e->n_threads_batch);
        return safe_new_jstring(env, out);
    } catch (const std::exception& ex) {
        set_error(std::string("nativeModelInfo exception: ") + ex.what());
        return safe_new_jstring(env, "");
    } catch (...) {
        set_error("nativeModelInfo unknown exception.");
        return safe_new_jstring(env, "");
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeSystemInfo(JNIEnv* env, jobject) {
    try {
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
        return safe_new_jstring(env, copy);
    } catch (const std::exception& ex) {
        set_error(std::string("nativeSystemInfo exception: ") + ex.what());
        return safe_new_jstring(env, "");
    } catch (...) {
        set_error("nativeSystemInfo unknown exception.");
        return safe_new_jstring(env, "");
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_LlamaNativeBridge_nativeLastError(JNIEnv* env, jobject) {
    try {
        std::string copy;
        {
            std::lock_guard<std::mutex> lock(g_state_mutex);
            copy = g_last_error;
        }
        return safe_new_jstring(env, copy);
    } catch (...) {
        return env->NewStringUTF("");
    }
}

}  // extern "C"
