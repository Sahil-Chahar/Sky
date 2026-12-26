#include "needle.h"
#include <jni.h>
#include <android/log.h>
#include <sys/stat.h>

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <exception>
#include <fstream>
#include <limits>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#define LOG_TAG "NeedleJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// N2: Serialize all accesses to g_state (and nativeLastError copies) with a mutex so direct
// callers from multiple threads cannot race or trigger string UAF.
std::mutex g_needle_mutex;

// N14 / N15: Modified UTF-8 <-> standard UTF-8 helpers.
std::string mutf8_to_utf8(const char* s, size_t len) {
    std::string out;
    out.reserve(len);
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
    size_t i = 0;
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
            append_cp(0x10000u + (((hi - 0xD800u) << 10) | (lo - 0xDC00u)));
            i += 6;
        } else {
            out.push_back(static_cast<char>(b0));
            ++i;
        }
    }
    return out;
}

std::string utf8_to_mutf8(const char* s, size_t n) {
    std::string out;
    out.reserve(n);
    auto emit_replacement = [&]() {
        out.push_back(static_cast<char>(0xEF));
        out.push_back(static_cast<char>(0xBF));
        out.push_back(static_cast<char>(0xBD));
    };
    size_t i = 0;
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

jstring safe_new_jstring(JNIEnv* env, const char* data, size_t len) {
    if (!data || len == 0) return env->NewStringUTF("");
    const std::string mutf8 = utf8_to_mutf8(data, len);
    return env->NewStringUTF(mutf8.c_str());
}

bool read_jstring(JNIEnv* env, jstring s, std::string& out) {
    out.clear();
    if (!s) return true;
    if (env->ExceptionCheck()) return false;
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

} // namespace

#ifndef HAVE_PREBUILT_LIBNEEDLE

namespace {

struct GlobalNeedleState {
    bool initialized = false;
    std::string needle_path;
    std::string whistle_path;
    std::string system_prompt;
    std::string tools_json;
    std::string last_error;
    size_t needle_file_bytes = 0;
    size_t whistle_file_bytes = 0;
    int static_prefix_tokens = 0;
} g_state;

thread_local std::string tl_last_error_copy;

void set_error_locked(const std::string& msg) {
    g_state.last_error = msg;
    LOGE("%s", msg.c_str());
}

// N30: Verify regular file via stat(), file.good(), minimum size, and "CACT" magic bytes.
bool verify_cact_file(const char* path, size_t* out_size) {
    if (!path || std::strlen(path) == 0 || !out_size) return false;
    struct stat st{};
    if (stat(path, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 16) return false;

    std::ifstream file(path, std::ios::binary);
    if (!file.is_open() || !file.good()) return false;
    char magic[4] = {0, 0, 0, 0};
    file.read(magic, 4);
    if (!file.good() || std::memcmp(magic, "CACT", 4) != 0) return false;

    *out_size = static_cast<size_t>(st.st_size);
    return true;
}

uint32_t fnv1a_hash(const std::string& str, uint32_t seed = 2166136261u) {
    uint32_t h = seed;
    for (unsigned char c : str) {
        h ^= c;
        h *= 16777619u;
    }
    return h;
}

} // namespace

extern "C" {

int needle_init(
    const char* needle_model_path,
    const char* whistle_model_path,
    const char* system_prompt,
    const char* tools_json
) {
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    size_t needle_sz = 0;
    if (!verify_cact_file(needle_model_path, &needle_sz)) {
        set_error_locked("needle_init: failed to open or verify CACT file at path: " +
                         std::string(needle_model_path ? needle_model_path : "null"));
        return -1;
    }

    size_t whistle_sz = 0;
    if (whistle_model_path && std::strlen(whistle_model_path) > 0) {
        if (!verify_cact_file(whistle_model_path, &whistle_sz)) {
            set_error_locked("needle_init: failed to open or verify whistle CACT file at path: " +
                             std::string(whistle_model_path));
            return -2;
        }
    }

    g_state.needle_path = needle_model_path;
    g_state.whistle_path = whistle_model_path ? whistle_model_path : "";
    g_state.system_prompt = system_prompt ? system_prompt : "";
    g_state.tools_json = tools_json ? tools_json : "[]";
    g_state.needle_file_bytes = needle_sz;
    g_state.whistle_file_bytes = whistle_sz;
    const size_t total_len = g_state.system_prompt.size() + g_state.tools_json.size();
    const size_t est = total_len / 4 + 32;
    g_state.static_prefix_tokens = static_cast<int>(
        std::min<size_t>(est, static_cast<size_t>(std::numeric_limits<int>::max()))
    );
    g_state.initialized = true;
    g_state.last_error.clear();

    LOGI("needle_init (stub) succeeded: needle=%zu bytes, whistle=%zu bytes, prefix_tokens=%d",
         needle_sz, whistle_sz, g_state.static_prefix_tokens);
    return g_state.static_prefix_tokens;
}

int needle_transcribe(
    const float* pcm_16k_mono,
    size_t num_samples,
    char* out_buf,
    size_t out_buf_size
) {
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (!g_state.initialized) {
        set_error_locked("needle_transcribe called before needle_init");
        return -1;
    }
    if (!pcm_16k_mono || num_samples == 0 || !out_buf || out_buf_size == 0) {
        set_error_locked("needle_transcribe: invalid PCM buffer or output capacity");
        return -2;
    }

    // N29: Compute in double and skip non-finite samples so JSON never contains nan/inf.
    double sum_sq = 0.0;
    double peak = 0.0;
    size_t valid_samples = 0;
    size_t zcr = 0;
    bool has_prev = false;
    double prev = 0.0;
    for (size_t i = 0; i < num_samples; ++i) {
        const double ds = static_cast<double>(pcm_16k_mono[i]);
        if (!std::isfinite(ds)) continue;
        sum_sq += ds * ds;
        const double a = std::fabs(ds);
        if (a > peak) peak = a;
        if (has_prev && ((prev >= 0.0) != (ds >= 0.0))) {
            zcr++;
        }
        prev = ds;
        has_prev = true;
        valid_samples++;
    }
    const double rms = valid_samples > 0 ? std::sqrt(sum_sq / static_cast<double>(valid_samples)) : 0.0;
    const double duration_sec = static_cast<double>(num_samples) / 16000.0;

    std::ostringstream oss;
    oss << "{\"stub\":true"
        << ",\"rms\":" << (std::isfinite(rms) ? rms : 0.0)
        << ",\"peak\":" << (std::isfinite(peak) ? peak : 0.0)
        << ",\"zcr\":" << zcr
        << ",\"duration_sec\":" << (std::isfinite(duration_sec) ? duration_sec : 0.0)
        << ",\"whistle_loaded\":" << (g_state.whistle_file_bytes > 0 ? "true" : "false")
        << "}";

    const std::string res = oss.str();
    if (res.size() + 1 > out_buf_size) {
        set_error_locked("needle_transcribe: output buffer too small");
        return -3;
    }
    std::memcpy(out_buf, res.c_str(), res.size() + 1);
    return static_cast<int>(res.size());
}

int needle_complete(
    const char* prompt_text,
    int max_new_tokens,
    char* out_json_buf,
    size_t out_buf_size
) {
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (!g_state.initialized) {
        set_error_locked("needle_complete called before needle_init");
        return -1;
    }
    if (!prompt_text || !out_json_buf || out_buf_size == 0) {
        set_error_locked("needle_complete: null prompt or output buffer");
        return -2;
    }
    if (max_new_tokens <= 0) {
        max_new_tokens = 128;
    }

    // N9: Honest stub metadata (libneedle.a not linked).
    std::ostringstream oss;
    oss << "{\"engine\":\"needle3-stub\",\"stub\":true,\"prefix_tokens\":"
        << g_state.static_prefix_tokens
        << ",\"max_new_tokens\":" << max_new_tokens
        << ",\"needle_bytes\":" << g_state.needle_file_bytes << "}";

    const std::string res = oss.str();
    if (res.size() + 1 > out_buf_size) {
        set_error_locked("needle_complete: out_json_buf capacity exceeded");
        return -3;
    }
    std::memcpy(out_json_buf, res.c_str(), res.size() + 1);
    return static_cast<int>(res.size());
}

int needle_embed(
    const char* text,
    float* out_floats,
    size_t max_dims
) {
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    if (!text || !out_floats || max_dims == 0) {
        set_error_locked("needle_embed: invalid arguments");
        return -1;
    }

    const size_t dims = std::min<size_t>(max_dims, 384);
    std::memset(out_floats, 0, dims * sizeof(float));

    std::string s(text);
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c) {
        return static_cast<char>(std::tolower(c));
    });

    // N11: Mask with 0x7FFFFFFFu so native and Kotlin JVM fallback map tokens identically.
    std::string token;
    for (size_t i = 0; i <= s.size(); ++i) {
        const unsigned char uc = (i < s.size()) ? static_cast<unsigned char>(s[i]) : static_cast<unsigned char>(' ');
        if (std::isalnum(uc)) {
            token.push_back(static_cast<char>(uc));
        } else if (!token.empty()) {
            const uint32_t h1 = fnv1a_hash(token, 2166136261u);
            const uint32_t h2 = fnv1a_hash(token, 1469598103u);
            const size_t idx1 = (h1 & 0x7FFFFFFFu) % dims;
            const size_t idx2 = (h2 & 0x7FFFFFFFu) % dims;
            const float sign1 = (h1 & 1u) ? 1.0f : -1.0f;
            const float sign2 = (h2 & 2u) ? 0.5f : -0.5f;
            out_floats[idx1] += sign1;
            out_floats[idx2] += sign2;

            if (token.size() >= 3) {
                for (size_t j = 0; j + 3 <= token.size(); ++j) {
                    const std::string trigram = token.substr(j, 3);
                    const uint32_t ht = fnv1a_hash(trigram, 314159265u);
                    out_floats[(ht & 0x7FFFFFFFu) % dims] += ((ht & 1u) ? 0.35f : -0.35f);
                }
            }
            token.clear();
        }
    }

    // L2 normalize in double to avoid intermediate overflow/underflow.
    double norm_sq = 0.0;
    for (size_t i = 0; i < dims; ++i) {
        const double v = static_cast<double>(out_floats[i]);
        norm_sq += v * v;
    }
    if (norm_sq > 1e-12 && std::isfinite(norm_sq)) {
        const double inv_norm = 1.0 / std::sqrt(norm_sq);
        for (size_t i = 0; i < dims; ++i) {
            out_floats[i] = static_cast<float>(static_cast<double>(out_floats[i]) * inv_norm);
        }
    }
    return static_cast<int>(dims);
}

const char* needle_last_error(void) {
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    tl_last_error_copy = g_state.last_error;
    return tl_last_error_copy.c_str();
}

void needle_free(void) {
    // N28: Reset every state field completely.
    std::lock_guard<std::mutex> lock(g_needle_mutex);
    g_state.initialized = false;
    g_state.needle_path.clear();
    g_state.whistle_path.clear();
    g_state.system_prompt.clear();
    g_state.tools_json.clear();
    g_state.last_error.clear();
    g_state.needle_file_bytes = 0;
    g_state.whistle_file_bytes = 0;
    g_state.static_prefix_tokens = 0;
}

} // extern "C"

#endif // HAVE_PREBUILT_LIBNEEDLE

extern "C" JNIEXPORT jint JNICALL
Java_com_example_engine_CactusNativeBridge_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jstring needlePath,
    jstring whistlePath,
    jstring systemPrompt,
    jstring toolsJson
) {
    try {
        std::string n_path, w_path, s_prompt, t_json;
        if (!read_jstring(env, needlePath, n_path) ||
            !read_jstring(env, whistlePath, w_path) ||
            !read_jstring(env, systemPrompt, s_prompt) ||
            !read_jstring(env, toolsJson, t_json)) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return -10;
        }
#ifdef HAVE_PREBUILT_LIBNEEDLE
        std::lock_guard<std::mutex> lock(g_needle_mutex);
#endif
        return needle_init(
            needlePath ? n_path.c_str() : nullptr,
            whistlePath ? w_path.c_str() : nullptr,
            systemPrompt ? s_prompt.c_str() : nullptr,
            toolsJson ? t_json.c_str() : nullptr
        );
    } catch (const std::exception& ex) {
        LOGE("nativeInit exception: %s", ex.what());
        return -11;
    } catch (...) {
        LOGE("nativeInit unknown exception");
        return -11;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_engine_CactusNativeBridge_nativeTranscribe(
    JNIEnv* env,
    jobject /* thiz */,
    jfloatArray pcmSamples
) {
    try {
        if (!pcmSamples) return safe_new_jstring(env, "", 0);
        const jsize len = env->GetArrayLength(pcmSamples);
        if (len <= 0 || env->ExceptionCheck()) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return safe_new_jstring(env, "", 0);
        }
        jfloat* samples = env->GetFloatArrayElements(pcmSamples, nullptr);
        if (!samples || env->ExceptionCheck()) {  // N3
            if (env->ExceptionCheck()) env->ExceptionClear();
            return safe_new_jstring(env, "", 0);
        }
        struct ArrayGuard {
            JNIEnv* env;
            jfloatArray arr;
            jfloat* ptr;
            ~ArrayGuard() { env->ReleaseFloatArrayElements(arr, ptr, JNI_ABORT); }
        } guard{env, pcmSamples, samples};

        std::vector<char> buf(4096, 0);
        int written;
        {
#ifdef HAVE_PREBUILT_LIBNEEDLE
            std::lock_guard<std::mutex> lock(g_needle_mutex);
#endif
            written = needle_transcribe(samples, static_cast<size_t>(len), buf.data(), buf.size());
        }
        // N13: Guard truncation / missing NUL terminator.
        if (written < 0 || static_cast<size_t>(written) >= buf.size()) {
            return safe_new_jstring(env, "", 0);
        }
        buf[buf.size() - 1] = '\0';
        const size_t safe_len = strnlen(buf.data(), static_cast<size_t>(written));
        return safe_new_jstring(env, buf.data(), safe_len);
    } catch (...) {
        return env->NewStringUTF("");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_engine_CactusNativeBridge_nativeComplete(
    JNIEnv* env,
    jobject /* thiz */,
    jstring promptText,
    jint maxNewTokens
) {
    try {
        std::string prompt;
        if (!read_jstring(env, promptText, prompt)) {  // N4
            if (env->ExceptionCheck()) env->ExceptionClear();
            return safe_new_jstring(env, "", 0);
        }
        std::vector<char> buf(16384, 0);
        int written;
        {
#ifdef HAVE_PREBUILT_LIBNEEDLE
            std::lock_guard<std::mutex> lock(g_needle_mutex);
#endif
            written = needle_complete(prompt.c_str(), maxNewTokens, buf.data(), buf.size());
        }
        if (written < 0 || static_cast<size_t>(written) >= buf.size()) {  // N13
            return safe_new_jstring(env, "", 0);
        }
        buf[buf.size() - 1] = '\0';
        const size_t safe_len = strnlen(buf.data(), static_cast<size_t>(written));
        return safe_new_jstring(env, buf.data(), safe_len);
    } catch (...) {
        return env->NewStringUTF("");
    }
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_engine_CactusNativeBridge_nativeEmbed(
    JNIEnv* env,
    jobject /* thiz */,
    jstring text,
    jint maxDims
) {
    try {
        std::string c_text;
        if (!read_jstring(env, text, c_text)) {  // N4
            if (env->ExceptionCheck()) env->ExceptionClear();
            return env->NewFloatArray(0);
        }
        const size_t cap = (maxDims > 0 && maxDims <= 1024) ? static_cast<size_t>(maxDims) : 384;
        std::vector<float> vec(cap, 0.0f);
        int dims;
        {
#ifdef HAVE_PREBUILT_LIBNEEDLE
            std::lock_guard<std::mutex> lock(g_needle_mutex);
#endif
            dims = needle_embed(c_text.c_str(), vec.data(), cap);
        }
        if (dims <= 0 || static_cast<size_t>(dims) > cap) {  // N5
            return env->NewFloatArray(0);
        }
        jfloatArray result = env->NewFloatArray(dims);
        if (!result || env->ExceptionCheck()) {  // N5
            return nullptr;
        }
        env->SetFloatArrayRegion(result, 0, dims, vec.data());
        return result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_engine_CactusNativeBridge_nativeLastError(
    JNIEnv* env,
    jobject /* thiz */
) {
    try {
#ifdef HAVE_PREBUILT_LIBNEEDLE
        std::lock_guard<std::mutex> lock(g_needle_mutex);
#endif
        const char* err = needle_last_error();
        return safe_new_jstring(env, err ? err : "", err ? std::strlen(err) : 0);
    } catch (...) {
        return env->NewStringUTF("");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_engine_CactusNativeBridge_nativeFree(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    try {
#ifdef HAVE_PREBUILT_LIBNEEDLE
        std::lock_guard<std::mutex> lock(g_needle_mutex);
#endif
        needle_free();
    } catch (...) {
        // never let exceptions cross JNI
    }
}
