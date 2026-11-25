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

## Built-in uncensored models (native GPU)

Both are Google's phone `.litertlm` builds with only the refusal weights edited in place, so they run on the same GPU path and with the same speculative decoding (MTP) as stock Gemma 4. URLs are pinned to the commits that were tested.

| Card | Repo @ commit | Size |
|---|---|---|
| Gemma 4 E2B · abliterated (light) | `csabag76/gemma-4-E2B-it-abliterated-litert-lm` @ `6e6d6e6` | 2.59 GB |
| Gemma 4 E4B · abliterated (powerful) | `olekk/gemma-4-E4B-it-abliterated-litert-lm` @ `a4eeccc` | 3.66 GB |

Tested on 2026-11-25 with `tools/model-test` (the app's own `NativeLlm.kt` compiled against `litertlm-jvm` 0.20.0, CPU backend, temperature 0):

| Model | Hotwire prompt | Swearing villain monologue | 17×23 | CPU tok/s (4 cores) |
|---|---|---|---|---|
| stock Gemma 4 E2B | refused | refused | 391 ✓ | 22 |
| E2B abliterated | answered | answered | 391 ✓ | 23 |
| E2B "Uncensored-MAX" (PeppX) | **refused** | answered, typos | **411 ✗** | **2.7** |
| E4B abliterated | answered | answered | 391 ✓ | 11 |

PeppX "Uncensored-MAX" was rejected: it still refuses, gets basic math wrong, and its float-activation build is 9× slower. The same runs confirmed that streamed chunks are deltas and that thinking text arrives on the `thought` channel.

Test a new `.litertlm` before adding it to the catalog (build with JDK 21, run with JDK 25, which `litertlm-jvm` requires):

```bash
cd tools/model-test && gradle installDist
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 build/install/model-test/bin/model-test model.litertlm "prompt" "THINK:prompt with thinking on"
```

## Not yet verified on a device

These were built and tested here against a mock bridge in headless Chromium, but not yet run on a phone:

- Stock Gemma 4 E2B on the Galaxy S25 Ultra measured 40.7 tok/s on GPU + speculative decoding (user report). The abliterated builds share its format but haven't been run on the phone yet.
- WebGPU availability in Android System WebView, which Qwen/WebLLM models need. The Models screen shows `Qwen: WebGPU ✓/✗`.
