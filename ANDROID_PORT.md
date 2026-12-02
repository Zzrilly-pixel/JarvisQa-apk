# Jarvis for Android (Galaxy J4 / Android 9 port)

Status: **source complete, never compiled or run.** It was written in a workspace with no Android SDK and no access to
Google/Gradle/npm hosts. The only code actually executed so far is `Safety.kt` + `SafetyTest.kt` (11 tests, compiled with a
bundled Kotlin compiler, all pass). Everything else is untested until the GitHub Actions build runs. Expect a few compile
errors on the first run; paste the log back and they get fixed.

## 1. Audit of the original (EricTechPro/jarvis, v0.2.12, AGPL-3.0)
- Tauri 2 desktop shell (Rust, `showcase/tauri/src-tauri`, ~3.5k lines in `src/`) + web UI (`showcase/jarvis`, overlay/notch/ink/glass for desktop windows).
- Agent = Node 22 sidecar (`showcase/tauri/sidecar`, ~28k lines incl. `sidekick.mjs`, `tools.mjs`, `safety.mjs`, `live.mjs`, `providers.mjs`), built on `@kenkaiiii/gg-*`, `@anthropic-ai/claude-agent-sdk` (spawns the Claude CLI), `@google/genai`.
- Helpers: macOS Swift (voice, hands, screenshots), Windows Rust (`voice-win` Parakeet/ONNX speech, `hands-win` UI Automation), Linux uses voice-win + GTK/X11.
- Models: Gemini (classic + Gemini Live), Claude, ChatGPT/OpenAI, local (Ollama/LM Studio), plus others via gg-core.
- Safety: every tool passes `safety.mjs` (risky-click regex, secret/system path rules, command rules, fetch SSRF checks); `allowActions=false`, `skipAllow=false` by default.
- 100+ sidecar tests, CI on macOS/Windows/Linux.

**Missing from the ZIP (referenced but absent):** `docs/art/*.gif`, `slides/`, `sidecar/bench/memory.mjs`, built `binaries/` and `dist/`, `node_modules`. None block the Android port. The sidecar tests could not be run here (no `node_modules`, npm unreachable); the dependency-free ones (`safety`, `live`) pass.

## 2. Why this is a native Kotlin port, not "Tauri on Android"
| Original piece | On Android 9 / J4 | Decision |
|---|---|---|
| Node 22 sidecar | No supported Node for Android 9 (and the J4 is a low-end, possibly 32-bit userland phone); `claude-agent-sdk` needs the Claude CLI as a child process | Re-implemented the agent loop in Kotlin |
| Tauri 2 Android | Possible (API 24+), but its job here would be only a WebView; screen capture, accessibility and foreground services must be Kotlin anyway, and the desktop UI is an overlay/notch design | Native Android UI |
| macOS/Windows "hands" | Don't exist | Replaced by AccessibilityService (`JarvisAccessibilityService`) |
| Parakeet/ONNX voice, global hotkeys | Too heavy for a J4; no hotkeys | Android `SpeechRecognizer`/`TextToSpeech`, plus Gemini Live audio |
| ScreenCaptureKit/Win32 screenshots | n/a | `MediaProjection` |
| ARM architecture | App has **no native libraries**, so a single APK runs on armeabi-v7a and arm64-v8a. Not tested on a device. | |

Ported faithfully: Gemini Live protocol and session-resumption logic (`live.mjs` -> `GeminiLive.kt`, same event model), `RISKY_CLICK` regex copied verbatim (+ Bengali terms), hands-off/financial app lists (HANDS_OFF analogue), log redaction, provider selection, loop guard, default safety flags, original system-prompt rules (untrusted screen text, no pretending).

## 3. What is implemented (all unverified on a device)
- Classic agent with tool loop: Gemini, Claude, OpenAI, local OpenAI-compatible server; BYO key in `EncryptedSharedPreferences`; model editable.
- Gemini Live voice: 16 kHz mic in (echo cancellation if the phone offers it), 24 kHz out, server VAD, true barge-in, tool calls, reconnect via resumption handle.
- Live Screen: consent dialog -> Android's own capture dialog -> foreground service with persistent notification (Pause/Resume/Stop). Frames: downscaled (default 640 px), JPEG q50, sent only when the screen changed, sampler backs off when idle. Pause detaches the capture surface. Stops on Stop, "Stop everything", or when Android ends the projection.
- Phone control tools: `read_screen, tap, tap_at, type_text, scroll, press_key, open_app, open_url, wait`. Off until "Allow Jarvis to act" is on AND the Accessibility service is enabled. Yes/No box (accessibility overlay) for risky taps; never types into password fields; never operates itself, terminals, password managers, package installer; asks in money apps (bKash, Nagad, Rocket, Google Pay...).
- UI: orb, status, transcript (persisted history), Talk / Live voice / Live Screen / Pause / Stop, typed input, settings (provider, model, key, Live model/voice, language en/bn/auto, rate, pitch, safety switches, frame cost).

## 4. Honest limitations
- **Classic voice is turn-based**, not full duplex. Tapping Talk interrupts speech. Real barge-in only in Live mode; use headphones if the phone has no echo cancellation.
- Speech recognition/TTS depend on Google "Speech Services" on the phone; Bengali needs a bn voice installed. Cloud recognition needs internet.
- Live mode needs a **Gemini** key and a Live-capable model; the default name `gemini-3.8-live` is copied from the original and is **not verified** here. Editable in Settings. Free tiers have limits; Jarvis doesn't make anything free.
- Apps that mark windows secure (banking, some video) show black in capture and expose no accessibility text; Jarvis will say it can't see.
- Accessibility taps can fail in games/custom-drawn UIs. Starting apps from the background works on Android 9; Android 10+ may refuse (reported to the user).
- Local models must run on another machine; the J4 can't host one.
- Not ported: second brain, skills/jobs/commitments, MCP, Claude Code/Codex bridges, draw/point overlay, wake word, Fish/Gemini TTS voices, web_search/files/shell tools (no shell on a phone). See "Remaining".
- Release APK is unsigned; only the debug APK is built.

## 5. Remaining work
1. First CI run: fix compile errors; run unit tests (`SafetyTest`, `LiveParserTest`).
2. Device test on a real J4: capture, AEC, memory use, battery, accessibility on Samsung One UI.
3. Verify the Live model name and voices against Google's current docs.
4. Port: reminders/commitments, second-brain notes, web search tool, on-screen pointer overlay, wake word.
5. Instrumented tests; release signing via GitHub secrets (optional).

## 6. Build and install
**Cloud build:** push the repo to GitHub -> Actions -> "Android APK" (runs on push to `android/**`, or "Run workflow") -> download artifact `jarvis-android-debug-apk` (zip containing `app-debug.apk`).
**Local:** JDK 17 + Android SDK 34, `cd android && ./gradlew testDebugUnitTest assembleDebug`.

**Install on the J4 (no PC):** open the artifact link on the phone's browser (GitHub app/Chrome), unzip with Files by Google or My Files, tap `app-debug.apk`, allow "Install unknown apps" for that app when asked, install. Open Jarvis:
1. Settings -> choose provider, paste key (Gemini key is free to create at aistudio.google.com/apikey; usage limits apply).
2. Allow microphone. Tap **Talk** (classic) or **Live voice** (Gemini Live).
3. Phone control (optional): Settings -> turn on "Allow Jarvis to act on my phone" -> Open Accessibility settings -> Jarvis -> turn on.
4. **Start Live Screen** -> read the dialog -> Android's capture prompt -> Start now. A notification shows while sharing; Pause/Stop there or in the app.

## 7. Licence
AGPL-3.0 (same as upstream); original credits (Roamies, gg-framework) stay in the root README. If you distribute the APK you must offer this source. Third-party libraries: OkHttp, AndroidX, kotlinx.coroutines (Apache-2.0); add them to `THIRD_PARTY_NOTICES.md` before release.
