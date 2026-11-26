# Nebula (Android)

Your on-device AI chat, packaged as a native Android app. The UI is the Nebula web app (`app/src/main/assets/www/index.html`), hosted in a WebView. The heavy work runs natively:

| Part | HTML version | APK |
|---|---|---|
| Gemma 4 (E2B / E4B / 12B / 26B / 31B) | LiteRT-LM WebGPU (wasm) | **LiteRT-LM native** (`litertlm-android` 0.20.0): GPU via OpenCL, CPU fallback, optional speculative decoding (off by default) |
| Gemma model files | `-gpu.litertlm` web builds, stored as 32 MB IndexedDB chunks, re-joined into one Blob on every load | Android `.litertlm` builds, one file in app-private storage, memory-mapped by the runtime |
| Model downloads | `fetch` in a tab, stops when the tab sleeps | Foreground service: 4 parallel ranged connections, 16 MB resumable pieces, wake + Wi-Fi lock, progress notification with Pause |
| Qwen (WebLLM) | CDN import | `web-llm` 0.2.85 bundled in the APK (no CDN); still WebGPU in Android System WebView |
| Ollama | same | same (page origin is `http://localhost`, which Ollama allows by default) |
| Save code / export chats | `<a download>` | Native save to **Downloads/Nebula** |

The same `index.html` still works as a standalone page in a browser: every native path is behind `NATIVE`, which is `null` outside the app.

## Research agent (🌐 / 🔬 chip)

Works the way Hugging Face Chat's web search does, and is tuned for small on-device models. The model only writes search queries and the final answer; code does the rest:

1. **Plan:** long or vague questions are turned into 1 (Search) or 3 (Research) keyword queries by the model.
2. **Search natively** (`WebFetch.kt`, so no CORS limits and no proxy). Engines in order: your Brave Search key if set, then DuckDuckGo, Bing, Mojeek, and Wikipedia search. Captcha pages and off-topic results are detected, and the agent moves on to the next engine.
3. **Read** the top 3 (Search) or 5 (Research) pages in parallel and extract readable text; info-box rows become `Label: value` lines.
4. **Rank** passages with BM25 against the question and queries; every source gets its best passage, and the rest fill a context budget sized to the model.
5. **Follow up (Research only):** the model names one gap, and the agent searches and reads again.
6. **Answer** with `[n]` citations. They're clickable and open a built-in reader, with ↗ to open the page in the browser.

The chip cycles **Web: auto** (look things up only for factual questions) → **Search** (every message) → **Research** (deep). Web text is passed to the model as untrusted data. The fetcher only opens public http(s) hosts, so a page can't make it reach your LAN.

Tested end to end on 2026-11-25: the app's UI and pipeline in Chromium, Gemma 4 E4B abliterated via `NativeLlm.kt`, and live web via `WebFetch.kt`. For example, "What chip does the S25 Ultra use…" gave "Snapdragon 8 Elite for Galaxy, 2 Oryon cores at 4.47 GHz plus 6 at 3.53 GHz [1]", from Wikipedia, in 39 s on a 4-core server CPU. From that datacenter IP, DuckDuckGo showed a bot check and Bing sometimes returned junk; on a phone's home or mobile IP both normally work.

## Vision: Gemma sees photos and reads text

Gemma 4 E2B and E4B `.litertlm` files include a vision encoder (the abliterated builds keep it). The app detects it with `ModelInfo.inputModalities()`, loads the encoder on the same backend as the model, and sends images as `Content.ImageBytes`. Tap ＋ to pick a photo or take one; camera shots stay in app-private cache and are deleted after an hour.

The encoder allows at most **280 tokens per image** (`maxVisionTokenBudget`), which blurs small print in a whole photo. So when a question needs reading (read, text, receipt, serial, translate, screenshot…), the app trims the background, then sends **4 overlapping tiles** (2×2, or 4 full-width strips for tall images) at full budget each. Settings → Engine → Image detail: Auto / Always read small text / Fast.

Measured on 2026-11-26 with `tools/model-test` (CPU), Gemma 4 E4B abliterated:

| Test | Result |
|---|---|
| Tilted receipt, monospace | all 7 items + prices, store, date, tax, total ✅ |
| Bar chart | best and worst month and values ✅ |
| Code screenshot | found the `- 1` bug and fixed it ✅ |
| Dense 11 px warranty card, one image | 3/6 facts |
| Same card, 4 tiles | **6/6** (serial K7Q-2291-XM4, support-intl@example.com, …) |
| Follow-up "What was the charger's warranty again?" | "6 months" from the photo, no web ✅ |

E2B reads text equally well when tiled, but it reasoned worse about what it read (it named the wrong most-expensive receipt item), so **E4B is the recommended vision model**.

Also in this release:
- The system prompt now holds only the date, and the exact time is prefixed to each message. The system prompt therefore stays stable and the live conversation (KV cache) can be reused between turns.
- When a conversation is rebuilt, the latest photo is resent.
- In auto mode, follow-ups about a recent photo stay in the chat instead of searching the web.

## Crash safety (1.3.1)

1.3.0 crashed on a Galaxy S25 Ultra at "Testing the model on the GPU". That build started every Gemma with the vision encoder on the GPU, and with speculative decoding newly off. Native crashes can't be caught, and auto-start then reloaded into the same crash. Since 1.3.1:

- **Models start text-only.** The vision encoder loads only when a photo is attached (GPU encoder, then CPU encoder). If vision can't start, the model keeps running text-only and the app says why.
- **Text ladder:** plain GPU → GPU+spec (the setup measured at ~40 tok/s on the S25 Ultra; the app warns that numbers can be garbled) → CPU.
- **Crash guard (`LoadPlan` + `CrashGuard`):** each native step's key is committed to disk before it runs. If the process dies in it, the next launch marks that key bad, skips it, and doesn't auto-load.
- **Settings → 🩺 Diagnostics:** Android's `ApplicationExitInfo` (native crash, low memory, ANR…, with memory use), the crashed and skipped setups, any Java crash stack, a Copy report button, and Reset safe mode.

## Memory (1.3.2)

On the S25 Ultra (12 GB), Android's diagnostics showed `killed: low memory` after the model had finished loading. Measured peak RSS on the desktop CPU runtime:

| Model | ctx 2K | ctx 4K | ctx 8K | + vision | + spec |
|---|---|---|---|---|---|
| E4B abliterated | 2.89 GB | 2.98 GB | 3.16 GB | +0.06 GB | +0.08 GB |
| E2B abliterated | – | 1.44 GB | 1.54 GB | | |

The weights dominate, and context, vision and speculative decoding add little. On the phone's GPU the weights are copied into GPU memory, which is the same RAM, so E4B on the GPU can exceed what Android lets one app hold. Google's S26 Ultra numbers show the CPU decodes nearly as fast (E2B: 46.9 vs 52.1 tok/s); only prompt reading is slower. On the CPU the weights stay file-backed, so the kernel can page them instead of killing the app.

- **Settings → Engine → Gemma runs on:** Auto (GPU; a model moves to CPU after Android kills the app for memory with it on the GPU) / GPU always / CPU.
- Memory kills are detected from `ApplicationExitInfo.REASON_LOW_MEMORY` plus the **engine trail** (`Trail`): every load, chat start, first token and finish is logged to disk with free RAM and app RSS. Diagnostics shows the last 16 steps.
- Phones default to a 4K context for E4B and bigger, and 8K for E2B.

## Qwen runs natively (1.3.4)

On the S25 Ultra, Qwen via WebLLM/WebGPU hit "Device was lost" even on "Hi". That's the WebView's WebGPU, which the app can't fix. So Qwen now runs on the native LiteRT-LM engine, like Gemma. Tested on 2026-11-26 through `NativeLlm.kt` (CPU here):

| Card | File | Hotwire | 17×23 | Peak RSS |
|---|---|---|---|---|
| Qwen3 0.6B | litert-community `Qwen3-0.6B.litertlm` @8d42ab5 | answered | ✓ | 1.9 GB |
| Qwen3 1.7B | litert-community `Qwen3_1.7B.litertlm` @c421cc3 | refused | ✓ | 3.2 GB |
| Qwen3.5 4B | litert-community `…mixed_int4_gpu_composite_v0200` @d1d2c9e | refused | ✓ | 3.6 GB |
| Qwen2.5 3B abliterated | Sean1357 `model.litertlm` @c5ef978 + ChatML override | answered | ✓ | 3.4 GB |
| (Qwen3 4B abliterated, internetov1488) | works with ChatML override | answered | ✓ | **5.6 GB**: not offered on phones |

Both community abliterated files ship a chat template the runtime can't execute ("Failed to apply template"). `NativeLlm` supplies its own ChatML template (`template: "chatml"`), and that fixed both. The WebGPU Qwen cards remain under "🧪 experimental".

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

## Speculative decoding is off by default

On a Galaxy S25 Ultra, `GPU+spec` (MTP drafter, `ADAPTIVE` mode) produced garbled multi-digit numbers ("202026" for 2026, "0198" for 2018). None of the app's regexes rewrite numbers; the only digit-touching ones are calculator input, search-query cleanup and `[1]`-style citations. On the desktop runtime, `CPU+spec` streamed the same years correctly in multi-token chunks (`2|0|18, 2|024`), so the corruption is in the phone's GPU speculative path. Plain `GPU` is now the default and is exact; the toggle in Settings → Engine says what it risks. The preference moved to a new key (`spec2`), so phones that had the old default switch over.

## Not yet verified on a device

These were built and tested here against a mock bridge in headless Chromium, but not yet run on a phone:

- Stock Gemma 4 E2B on the Galaxy S25 Ultra measured 40.7 tok/s on GPU + speculative decoding (user report). The abliterated builds share its format but haven't been run on the phone yet.
- WebGPU availability in Android System WebView, which Qwen/WebLLM models need. The Models screen shows `Qwen: WebGPU ✓/✗`.
