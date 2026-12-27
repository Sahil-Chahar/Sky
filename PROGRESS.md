# Sky (`com.sky.assistant`) — Milestone Progress Report

## Milestone Status Summary

| Milestone | Status | Verification |
| :--- | :---: | :--- |
| **M0 — Native Spike & Role Verification** | **COMPLETE** | Verified `llama.cpp` GGUF inspection/streaming, `needle_jni.cpp` honest stub (`"stub":true`) ready for `libneedle.a`, 384-d cosine similarity, and `Settings.ACTION_VOICE_INPUT_SETTINGS` assistant role detection. |
| **M1 — Chat, Neo 3D UI & Hugging Face Model Hub** | **COMPLETE** | Home Chat with empty state, drawer navigation with Pinned/Today/Yesterday/This week/Earlier grouping, Ghost Mode (zero DB/embedding/log/memory persistence), `Sky` / `Clay` / `Graphite` Light & Dark themes (WCAG >= 4.5:1 across gradient/inset/M3/code-span pairs), HF Hub search (debounced) + OAuth PKCE + PAT paste + resumable HTTP `Range` downloader + SAF local import. |
| **M2 — Voice Overlay, Risk-Tiered Tasks & Playground** | **COMPLETE** | `SkyVoiceInteractionService` + `SkyVoiceInteractionSession`, `SkyAssistActivity`, Quick Settings Tile, `3×1` Homescreen Widget, **24 built-in tools** with Tier 1 (>= 0.70 / >= 0.45 trigger floor) & Tier 2 (>= 0.85 + 3s cancelable countdown + lockscreen gate), reversible-only Undo, and Tool Playground diagnostic card. |
| **M3 — Guided Setup Wizard, Siri Glow/Orb/Wave & TTS Queue** | **COMPLETE** | 6-step Guided Setup Wizard (Runtime → DND → Write Settings → Battery → Android 13+ Restricted Settings & Accessibility → Default Assistant), smooth Canvas Siri Glow / Siri Orb / Siri Wave (`minSdk = 26`), and sentence-pipelined `TextToSpeech` with barge-in cancellation. |
| **M4 — Semantic Search & Screen Context (`onHandleAssist`)** | **COMPLETE** | Refcounted chunked non-preemptible embedding queue (defers new jobs while voice sessions are active) powering cosine-similarity search across chats, notes & memories, plus *"Ask about this screen"* (`AssistStructure` walker skipping password/sensitive inputs) routed strictly to Reply GGUF with all tools disabled. |

---

## What Works Out of the Box

1. **Power-Button & Multi-Entry Wake**:
   - System `VoiceInteractionService` / `VoiceInteractionSessionService` overlay when Sky is selected as the Default Digital Assistant.
   - Translucent `SkyAssistActivity` (`Intent.ACTION_ASSIST` / `ACTION_VOICE_COMMAND`), Quick Settings Tile, **`3×1`** Homescreen Widget, and launcher long-press shortcuts.
2. **Speech-to-Action Pipeline**:
   - Android `SpeechRecognizer` (prefers on-device recognition on API 33+ when available; falls back to the system recognizer otherwise) with live RMS level driving the Siri Glow/Orb/Wave visualizer.
   - Local intent router and 384-d embeddings (`needle_jni.cpp` honest stub pending `libneedle.a`) across the **24-tool** catalog.
3. **24 Built-In Tools with Honest Reversibility & Tier 2 Safety**:
   - **Reversible Tier 1 Tools (with working `Undo`)**: `flashlight`, `volume`, `brightness`, `do_not_disturb`, `add_task`, `complete_task`, `take_note`, `create_calendar_event`, `remember_fact`, `forget_memory`.
   - **Non-Reversible Tier 1 Tools (with quick app shortcut instead of fake Undo)**: `set_alarm`, `set_timer`, `open_app`, `navigate_to`, `web_search`, `wifi_toggle`, `bluetooth_toggle`, `media_control`, `list_tasks`, `battery_status`, `current_time`, `recall_memory`.
   - **Tier 2 Communication Tools (`send_sms`, `place_call`)**: Require confidence >= 0.85, block on lockscreen until unlocked, and display a 3-second cancelable countdown card (with optional per-tool *"Run instantly"* override in Settings).
4. **Performance & Thermal Discipline**:
   - Reply GGUF weights load **only after** the router returns `RouteToReplyModel`.
   - Live prompt prefill while typing defaults to **OFF** to eliminate CPU contention with chat.
   - OpenMP enabled in `CMakeLists.txt` with auto 2–4 perf-core threads, `fast` optimized CI build type (`app-fast.apk`), plain `Text` streaming bubble, and skipped `BlurMaskFilter` inside dense lists.

---

## Known External Items & Platform Constraints

- **Default Assistant Selection (`ROLE_ASSISTANT`)**: Users must select Sky once in *Settings → Apps → Default apps → Digital assistant app* (Step 6 of the Setup Wizard).
- **Android 13+ Sideloaded Accessibility Gate**: Sideloaded APKs require *"Allow restricted settings"* in Sky's App Info screen before enabling Accessibility (Steps 5a & 5b of the Setup Wizard).
- **Wi-Fi & Bluetooth Toggling on API 29+**: Uses `SkyAccessibilityService` strictly on `com.android.systemui` when enabled; otherwise opens `Settings.Panel.ACTION_INTERNET_CONNECTIVITY` or `Settings.ACTION_BLUETOOTH_SETTINGS`.
- **Native Libraries**: `libneedle.a` is not bundled in this repo (`needle_jni.cpp` returns honest `"stub":true`). Verify `libomp.so` packaging on arm64 device builds when `GGML_OPENMP=ON`.
