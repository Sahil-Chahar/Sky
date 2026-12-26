# Sky · Local-First Android AI Assistant (`com.sky.assistant`)

**Sky** is a local-first Android digital assistant and conversational AI built with Kotlin, Jetpack Compose, and a custom **Neo 3D Neumorphic** design system (`Sky`, `Clay`, and `Graphite` palettes in Light and Dark modes).

Long-pressing the power button wakes Sky with a smooth Canvas **Siri Glow**, **Siri Orb**, or **Siri Wave** visualizer (`minSdk = 26`). Voice input runs through Android **`SpeechRecognizer`** (preferring on-device recognition on Android 13+ when supported, with fallback to the system recognizer if unavailable). Commands are routed locally across **24 built-in tools** (with native `needle_jni.cpp` ready as a stub pending `libneedle.a`), or answered by an on-device **Reply GGUF** model (`SmolLM2 360M Instruct Q8_0`, `Qwen 2.5 1.5B`, `Llama 3.2 1B`, `Gemma 2 2B`) via **`llama.cpp`**.

---

## Build Prerequisites

- **JDK 21** (or Android Studio bundled JDK)
- **Gradle 8.8+** / **AGP 8.11.0** / **Kotlin 2.2.10**
- **Android SDK** (`compileSdk` / `targetSdk` 36, `minSdk` 26)
- **NDK `29.0.13113456`** and **CMake `3.22.1`** for native `libllama_jni.so` (OpenMP enabled; verify `libomp.so` packaging on device builds)

---

## Quick Install & Sideload Guide

### Option A: Install via ADB (Computer + USB Debugging)
```bash
# Fast optimized debug-signed APK (recommended for testing chat speed):
gradle :app:assembleFast -PenableNativeBuild=true
adb install -r app/build/outputs/apk/fast/app-fast.apk

# Standard debug build:
gradle :app:installDebug -PenableNativeBuild=true
```

### Option B: Direct On-Device Sideload (No Computer Required)
1. **Recommended (Direct `.apk` without `.zip`)**: Open the **Releases** page of this GitHub repository on your Android phone, select **Sky APK (Latest)**, and download the APK directly, then tap it to install (grant *"Install unknown apps"* if prompted).
2. **Via GitHub Actions Artifact**: If downloading the artifact `.zip` from the **Actions** tab, **unzip/extract** the `.apk` first in your **Files** app before tapping to install — opening or renaming the `.zip` directly will fail with *"There is a problem while parsing the package"*.
3. **Requirements & Reinstall Note**: Requires **Android 8.0+ (API 26+)** on an **`arm64-v8a`** device. If `DEBUG_KEYSTORE_BASE64` is not configured in GitHub Actions secrets, CI uses an ephemeral debug keystore and reinstalling over an older CI build requires uninstalling first.

---

## Setting Sky as Your Power-Button Digital Assistant

Android restricts third-party apps from programmatically claiming `RoleManager.ROLE_ASSISTANT`. Use Sky's in-app **Guided Setup Wizard** (*Settings → Wizard* or the *Assistant Setup* pill in Chat) to step through the system settings in order:

1. **Step 1 — Runtime Permissions**: Grants Microphone (`RECORD_AUDIO`), Contacts (`READ_CONTACTS`), Phone (`CALL_PHONE`), SMS (`SEND_SMS`), and Calendar (`READ_CALENDAR` / `WRITE_CALENDAR`).
2. **Step 2 — Do Not Disturb Policy Access (`ACCESS_NOTIFICATION_POLICY`)**: Allows silent DND toggling.
3. **Step 3 — Modify System Settings (`WRITE_SETTINGS`)**: Allows silent screen brightness adjustment.
4. **Step 4 — Battery Optimization Exemption**: Prevents Android from evicting the warm assistant service.
5. **Step 5a / 5b — Sky Accessibility Service (Android 13+ Sideload Note)**:
   - On **Android 13+ (API 33+)**, open App Info via **5a**, tap **⋮ → Allow restricted settings**, then return and enable **Sky Assistant** via **5b** (scoped strictly to `com.android.systemui`).
6. **Step 6 — Default Digital Assistant (`ROLE_ASSISTANT`)**:
   - Opens `Settings.ACTION_VOICE_INPUT_SETTINGS`.
   - **Google Pixel / Stock Android**: *Settings → Apps → Default apps → Digital assistant app → Select **Sky***.
   - **Samsung One UI**: *Settings → Apps → Choose default apps → Digital assistant app → Select **Sky***, and set *Side button → Press and hold → Digital assistant*.

---

## Hugging Face Authentication (OAuth 2.0 PKCE + Personal Access Token)

All Starter Pack models (`HuggingFaceTB/SmolLM2-360M-Instruct-GGUF`) and curated ungated community GGUFs download with **zero sign-in required**.

To download gated repositories (such as official `meta-llama/Llama-3.2-1B-Instruct` or `google/gemma-2-2b-it`):
1. **Personal Access Token (Instant)**:
   - Create a `read` token at `https://huggingface.co/settings/tokens`.
   - Open *Drawer → Models → Key icon* and paste `hf_...`. Sky verifies the token via `GET https://huggingface.co/api/whoami-v2` and stores it encrypted with Android Keystore `AES/GCM/NoPadding` (AAD-bound, failing closed).
2. **OAuth 2.0 + PKCE (`com.sky.assistant://oauth-callback`)**:
   - Register a public Developer Application with redirect URI `com.sky.assistant://oauth-callback` and scopes `openid profile read-repos`.
   - Paste your Client ID in *Drawer → Models → Key icon* and tap **OAuth Sign-In**.
3. **Gated Model License Acceptance**:
   - If a download returns HTTP `401` or `403`, Sky shows a banner linking directly to the repository page on Hugging Face and exposes a Resume button on `GATED_403` download rows.

---

## Architecture Overview

| Layer | Implementation |
| :--- | :--- |
| **Assistant Entry Points** | `SkyVoiceInteractionService`, `SkyVoiceInteractionSessionService`, `SkyVoiceInteractionSession` (`onShow`, `onHide`, `onHandleAssist`), `SkyRecognitionService`, `SkyAssistActivity` (`ACTION_ASSIST`), `SkyQuickSettingsTileService`, `SkyWidgetProvider` (`3×1`), static `shortcuts.xml` |
| **Speech-to-Action Pipeline** | Android `SpeechRecognizer` (prefers on-device on API 33+, fallback when unavailable) → local router & 384-d embeddings (`needle_jni.cpp` honest stub ready for `libneedle.a`) on `Sky-Needle-SingleThread` |
| **Risk-Tiered Silent Executor** | **24 built-in tools**: **Tier 1** executes immediately at confidence >= 0.70 (or >= 0.45 with trigger keyword) with **Undo** strictly where reversible (`flashlight`, `volume`, `brightness`, `do_not_disturb`, `add_task`, `complete_task`, `take_note`, `create_calendar_event`, `remember_fact`, `forget_memory`); **Tier 2** (`send_sms`, `place_call`) requires confidence >= 0.85, device unlock, and a **3-second cancelable countdown** |
| **Conversational Reply Engine** | `llama.cpp` JNI (`libllama_jni.so`, `GGML_OPENMP=ON`, auto 2–4 perf cores), loaded **only after the router returns `RouteToReplyModel`** |
| **Screen Context Security** | *"Ask about this screen"* (`onHandleAssist` / `AssistStructure`, skipping password/sensitive autofill views) routes strictly to Reply GGUF with **all tools disabled** |
| **Model Integrity** | HTTPS-only downloads with Bearer header restricted to HF hosts, magic header (`GGUF`/`CACT`) checks, exact length checks when `Content-Length > 0`, and SHA-256 verification whenever Hugging Face supplies an LFS digest (`curated` entries omit hardcoded digests until live tree metadata is fetched) |
| **16 KB Page Alignment** | Configured in `app/src/main/cpp/CMakeLists.txt` with `-Wl,-z,max-page-size=16384` and `useLegacyPackaging = true` |
