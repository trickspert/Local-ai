# Nebula (Android)

Your on-device AI chat, packaged as a native Android app. The UI is the Nebula web app (`app/src/main/assets/www/index.html`), hosted in a WebView. The heavy work runs natively:

| Part | HTML version | APK |
|---|---|---|
| Gemma 4 (E2B / E4B / 12B / 26B / 31B) | LiteRT-LM WebGPU (wasm) | **LiteRT-LM native** (`litertlm-android` 0.20.0): GPU via OpenCL, speculative decoding, CPU fallback |
| Gemma model files | `-gpu.litertlm` web builds, stored as 32 MB IndexedDB chunks, re-joined into one Blob on every load | Android `.litertlm` builds, one file in app-private storage, memory-mapped by the runtime |
| Model downloads | `fetch` in a tab, stops when the tab sleeps | Foreground service: 4 parallel ranged connections, 16 MB resumable pieces, wake + Wi-Fi lock, progress notification with Pause |
| Qwen (WebLLM) | CDN import | `web-llm` 0.2.85 bundled in the APK (no CDN); still WebGPU in Android System WebView |
| Ollama | same | same (page origin is `http://localhost`, which Ollama allows by default) |
| Save code / export chats | `<a download>` | Native save to **Downloads/Nebula** |

The same `index.html` still works as a standalone page in a browser: every native path is behind `NATIVE`, which is `null` outside the app.

## Privacy

- Backups are off (`allowBackup=false`, and the data-extraction rules exclude everything), so chats, memory, models and keys never go to Google cloud backup or device transfer.
- Models and chats live in app-private storage. Release builds can't be inspected with WebView debugging.
- The Hugging Face token (Settings → Privacy) is stored in private SharedPreferences, not in page storage. It is never included in chats, exports or settings backups, and it is sent only to `huggingface.co`; redirects are followed by hand so CDNs never see it.
- Optional app lock (fingerprint / PIN), plus an option to hide the app from recents and block screenshots (`FLAG_SECURE`).
- The JS↔native bridge is an origin-locked `WebMessageListener`, so the sandboxed code-preview iframe can't call it.
- Safe Browsing URL checks are off, so page URLs aren't sent to Google.

### Private config (never committed)

Everything in `private/` is git-ignored:

```
private/
  keystore.properties      # storeFile, storePassword, keyAlias, keyPassword
  nebula-release.jks       # release signing key; keep a backup, since updates must use the same key
  nebula.private.json      # optional: your settings baked into the APK
```

`nebula.private.json` uses the same shape as a settings backup, for example:

```json
{ "settings": { "ollamaUrl": "http://192.168.1.50:11434", "custom": "Call me bro.", "persona": "direct" } }
```

At build time it's copied into the APK as `www/baked.json`. Without it, the APK ships `{}`.

## Build

Requirements: JDK 17+, Android SDK with platform 36 (set `sdk.dir` in `local.properties` or `ANDROID_HOME`).

```bash
./gradlew :app:testDebugUnitTest      # downloader unit tests
./gradlew :app:assembleRelease        # app/build/outputs/apk/release/app-release.apk
```

If `private/keystore.properties` is missing, release builds are signed with the debug key.

## Layout

```
app/src/main/java/app/nebula/ai/
  MainActivity.kt     WebView host (assets served at http://localhost), file picker, back, app lock, FLAG_SECURE
  Bridge.kt           JS ⇄ native ops: models.*, llm.*, file.save, clip.copy, prefs.*, info
  NativeLlm.kt        LiteRT-LM engine: GPU+spec → GPU → CPU, streaming, cancel, KV-cache reuse
  Downloads.kt        parallel resumable downloader + SAF import into private storage
  DownloadService.kt  foreground service + notification
  ChunkPlan.kt        pure range/resume math (unit-tested)
  Prefs.kt            private prefs + MediaStore file saver
app/src/main/assets/www/  index.html (UI), vendor/web-llm.js
```

## Not yet verified on a device

These were built and tested here against a mock bridge in headless Chromium, but not yet run on a phone:

- LiteRT-LM streaming: `onMessage` is treated as a delta (as Google's AI Edge Gallery does), and Gemma's thinking text is read from the `thought` channel.
- GPU + speculative decoding on the Galaxy S25 Ultra (Snapdragon 8 Elite). If init fails, the app falls back automatically to GPU without speculative decoding, then to CPU.
- WebGPU availability in Android System WebView, which Qwen/WebLLM models need. The Models screen shows `Qwen: WebGPU ✓/✗`.
