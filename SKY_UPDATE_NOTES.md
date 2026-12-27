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
  native context trimming, runtime-selected ARM CPU kernels (dotprod/i8mm/...).
* **Honest downloader**: failures show FAILED + reason (resume keeps the .part), GGUF magic + length + SHA-256
  checks, HTTPS only, token sent only to huggingface.co / hf.co, safe file names. Starter pack = SmolLM2 only.
* **Real speech-to-text** via Android `SpeechRecognizer` (`engine/SkySpeechToText.kt`), used by the assistant
  overlay and the chat mic. Mic level drives the animation.
* **Siri overlay rewritten** (`SiriWakeOverlay.kt`): smooth edge glow (Apple-Intelligence palette), Dynamic-Island
  pill, classic Siri waveform (new "Siri Wave" option in Settings). Single frame clock, zero per-frame allocation.
* **New logo**: launcher icon (adaptive + legacy), in-app emblem (`SkyEmblem`), blue dots removed.
* Stop keeps the partial reply; engine errors are shown in chat instead of being swallowed.
* **Security**: backup disabled, token store fails closed, call/SMS number validation (no USSD/short codes,
  multipart SMS), accessibility scope narrowed, `QUERY_ALL_PACKAGES` removed, `screen_context` extra bounded,
  real monochrome QS tile icon.

## Build requirements
* Android SDK **NDK 29.0.13113456** + **CMake 3.22.1** (CI workflow already updated). Without an NDK the app builds
  but the chat shows "native library not in this build".
* First native build downloads llama.cpp from GitHub (needs `git` + internet) and takes a few minutes.
  Offline alternative: `git clone --branch b12282 https://github.com/ggml-org/llama.cpp third_party/llama.cpp`.
* Build with `-PenableNativeBuild=true` if the SDK lives in a non-standard place.

## Try it
Models tab -> download *SmolLM2 360M* (or Qwen 2.5 1.5B) -> set as active -> chat. Logcat tag `SkyLlama`.

## Not verified here
Kotlin/Compose was syntax-checked but not compiled (no Android SDK in my sandbox); the C++ JNI was compiled against
the pinned llama.cpp headers. Run CI and send me the first error if any.
