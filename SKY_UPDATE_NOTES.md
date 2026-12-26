# Sky update notes

## What was actually wrong (found by reading the repo)
1. **There was no LLM.** `libllama_jni.so` only parsed the GGUF header; `streamCompletion` returned canned text.
2. **Downloads faked success.** Any HTTP/network/IO error wrote a ~24-byte placeholder file and marked the model
   *installed*. The Needle/Whistle "models" were placeholders too.
3. **Voice returned a canned sentence.** Any audio above the noise floor was "transcribed" as
   "What is my battery status".
4. Native code was built at `-O0` in debug builds, backups included chats + token store, the HF token fell back to
   plain Base64 when the keystore failed, the accessibility service listened to every window change, etc.

## What changed
* **Real llama.cpp inference** (pinned release `b12282`): `cpp/CMakeLists.txt`, `cpp/llama_jni.cpp`,
  `engine/LlamaNativeBridge.kt`. Streaming, stop, real tokens/s, embedded chat template (ChatML fallback),
  refcounted engine handle registry, native context trimming (`max_new` / block-retaining history), OpenMP enabled,
  auto 2–4 perf-core threads, runtime-selected ARM CPU kernels.
* **Honest downloader**: failures show `FAILED` + reason (resume keeps the `.part`), GGUF/CACT magic checks,
  exact length checks when `Content-Length > 0`, and SHA-256 verification whenever Hugging Face supplies an LFS
  digest (`curated` entries omit hardcoded digests until live tree metadata is fetched). HTTPS-only manual redirect
  loop keeping Bearer tokens strictly on `huggingface.co` / `hf.co`. Starter pack = SmolLM2 360M Q8_0 only.
* **Real speech-to-text** via Android `SpeechRecognizer` (`engine/SkySpeechToText.kt`, prefers on-device on API 33+
  with fallback to the system recognizer when unavailable). Mic level drives the animation.
* **Siri overlay** (`SiriWakeOverlay.kt`): smooth Canvas edge glow, Dynamic-Island pill, classic Siri waveform
  (honors reduced motion, stops loop when idle, clears status bar inset).
* **Audit & Slowness fixes**: Fixed 392 audit findings across native JNI, data layer, engine/broker, hub/downloads,
  tool executor, assistant overlay, ViewModel, Compose UI, theme WCAG contrast, tests, and docs, plus slowness fixes
  (`GGML_OPENMP=ON`, auto 2–4 threads, removed thermal thread drop, `fast` CI APK, plain `Text` streaming, no list
  `BlurMaskFilter`, `promptPrefillWhileTyping` default OFF, `TRIM_MEMORY_MODERATE`, memory dedup, and history cleanup).
* **Security**: backup disabled, Keystore AAD-bound token store failing closed, call/SMS number validation (blocks
  emergency/USSD/short codes, multipart SMS), accessibility scoped strictly to `com.android.systemui`,
  `QUERY_ALL_PACKAGES` removed, `screen_context` bounded + skips password/sensitive autofill views.

## Build requirements
* **JDK 21**, **Gradle 8.8+**, **AGP 8.11.0**, **Kotlin 2.2.10**
* Android SDK **NDK 29.0.13113456** + **CMake 3.22.1** (`compileSdk` / `targetSdk` 36, `minSdk` 26). Without an NDK
  the app builds but chat shows "native library not in this build".
* First native build downloads `llama.cpp` from GitHub (needs `git` + internet). Offline alternative:
  `git clone --branch b12282 https://github.com/ggml-org/llama.cpp third_party/llama.cpp`.
* Fast optimized APK: `gradle :app:assembleFast -PenableNativeBuild=true` -> `app/build/outputs/apk/fast/app-fast.apk`.
* Configure `DEBUG_KEYSTORE_BASE64` in GitHub Secrets to keep a persistent CI signing key across releases.
* Note: `libneedle.a` is not bundled in this repo (`needle_jni.cpp` remains an honest stub returning `"stub":true`).
