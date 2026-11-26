package app.nebula.ai

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * JS ⇄ native channel. Uses an origin-locked WebMessageListener (not addJavascriptInterface), so only
 * the app's own page (http://localhost) can reach it; the sandboxed code-preview iframe cannot.
 *
 * JS → native: {id, op, a}   native → JS: {id, ok, r | e}   events: {ev, d}
 */
class Bridge(private val act: MainActivity, private val web: WebView) {
    private val main = Handler(Looper.getMainLooper())
    private var proxy: JavaScriptReplyProxy? = null
    private val prefs = Prefs(act)
    private val fetcher = WebFetch(braveKey = { prefs.braveKey })
    val llm = NativeLlm(act.cacheDir, { m, t -> android.util.Log.w("NebulaLlm", m, t) },
        { ev, model, be, detail -> Trail.mark(act, ev, model, be, detail) })

    // streamed tokens are batched (~30 fps) so the page isn't flooded with one message per token
    private val tokBuf = StringBuilder()
    private var tokKind = ""; private var tokReq = ""
    private var flushPosted = false

    private val dlListener: (Downloads.Progress) -> Unit = { p -> event("dl", p.json()) }

    fun install() {
        WebViewCompat.addWebMessageListener(web, "NebulaNative", setOf(MainActivity.ORIGIN)) { _, msg, _, isMain, reply ->
            if (!isMain) return@addWebMessageListener
            proxy = reply
            val data = msg.data ?: return@addWebMessageListener
            val j = runCatching { JSONObject(data) }.getOrNull() ?: return@addWebMessageListener
            handle(j.optString("id"), j.optString("op"), j.optJSONObject("a") ?: JSONObject())
        }
        Downloads.addListener(dlListener)
    }

    fun dispose() { Downloads.removeListener(dlListener); llm.unload() }

    private fun post(s: String) { if (Looper.myLooper() == Looper.getMainLooper()) proxy?.postMessage(s) else main.post { proxy?.postMessage(s) } }
    private fun ok(id: String, r: Any? = null) = post(JSONObject().put("id", id).put("ok", true).put("r", r ?: JSONObject.NULL).toString())
    private fun fail(id: String, e: String) = post(JSONObject().put("id", id).put("ok", false).put("e", e).toString())
    fun event(ev: String, d: Any) = post(JSONObject().put("ev", ev).put("d", d).toString())

    private fun token(req: String, kind: String, text: String) = synchronized(tokBuf) {
        if (tokBuf.isNotEmpty() && (kind != tokKind || req != tokReq)) flushLocked()
        tokKind = kind; tokReq = req; tokBuf.append(text)
        if (!flushPosted) { flushPosted = true; main.postDelayed({ synchronized(tokBuf) { flushLocked() } }, 33) }
    }
    private fun flushLocked() {
        flushPosted = false
        if (tokBuf.isEmpty()) return
        event("tok", JSONObject().put("req", tokReq).put("kind", tokKind).put("t", tokBuf.toString()))
        tokBuf.setLength(0)
    }
    private fun flushTokens() = synchronized(tokBuf) { flushLocked() }

    private fun handle(id: String, op: String, a: JSONObject) {
        try {
            when (op) {
                "info" -> {
                    val mi = ActivityManager.MemoryInfo().also { act.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
                    ok(id, JSONObject().put("version", BuildConfig.VERSION_NAME).put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                        .put("android", Build.VERSION.RELEASE).put("soc", if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "")
                        .put("ramTotal", mi.totalMem).put("ramFree", mi.availMem)
                        .put("diskFree", Downloads.dir(act).usableSpace)
                        .put("model", llm.modelId ?: JSONObject.NULL).put("backend", llm.backend ?: JSONObject.NULL))
                }
                "models.list" -> ok(id, Downloads.list(act))
                "models.download" -> {
                    val mid = a.getString("id")
                    if (Downloads.modelFile(act, mid).exists()) { ok(id, "done"); return }
                    act.askNotificationPermission()
                    val started = Downloads.start(act, mid, a.getString("url"), a.optString("name", mid), prefs.hfToken.ifBlank { null })
                    ok(id, if (started) "started" else "running")
                }
                "models.cancel" -> { Downloads.cancel(a.getString("id")); ok(id) }
                "models.delete" -> {
                    val mid = a.getString("id")
                    if (llm.modelId == mid) llm.unload()
                    Downloads.delete(act, mid); ok(id)
                }
                "models.import" -> act.pickModelFile { uri: Uri? ->
                    if (uri == null) fail(id, "cancelled")
                    else ok(id, if (Downloads.import(act, a.getString("id"), uri)) "started" else "running")
                }
                "llm.load" -> {
                    val mid = a.getString("id")
                    val f = Downloads.modelFile(act, mid)
                    // auto: GPU, unless Android already killed the app for memory with this model on the GPU → CPU
                    val kills = act.guard.memKills(mid)
                    val mode = prefs.gpuMode
                    val useGpu = when (mode) { "cpu" -> false; "gpu" -> true; else -> kills == 0 }
                    llm.load(mid, f, a.optInt("ctx", 8192), useGpu, prefs.speculative && useGpu,
                        progress = { t -> event("llmload", t) },
                        result = { r -> r.fold({ ok(id, JSONObject().put("backend", it).put("vision", llm.hasVision).put("maxVisionTokens", llm.maxVisionTokens)
                                                        .put("visionError", llm.visionError ?: JSONObject.NULL)
                                                        .put("memSafe", mode == "auto" && kills > 0).put("memKills", kills).put("gpuMode", mode)) },
                                                { fail(id, it.message ?: it.toString()) }) },
                        wantVision = a.optBoolean("vision", false), guard = act.guard,
                        template = a.optString("template", "").ifBlank { null })
                }
                "llm.chat" -> {
                    val req = a.getString("req")
                    val hist = a.optJSONArray("history") ?: JSONArray()
                    val turns = (0 until hist.length()).map { hist.getJSONObject(it) }.map { t ->
                        NativeLlm.Turn(t.getString("role"), t.getString("content"),
                            t.optJSONArray("images")?.let { arr -> (0 until arr.length()).map { j -> android.util.Base64.decode(arr.getString(j), android.util.Base64.DEFAULT) } } ?: emptyList())
                    }
                    act.keepScreenOn(true)
                    llm.chat(NativeLlm.ChatReq(
                        system = a.optString("system"), history = turns, user = a.getString("user"),
                        think = a.optBoolean("think"), temperature = a.optDouble("temperature", 0.7),
                        topP = a.optDouble("topP", 0.95), topK = a.optInt("topK", 40),
                        maxTokens = a.optInt("maxTokens", 1024), reuse = a.optBoolean("reuse"),
                        images = a.optJSONArray("images")?.let { arr -> (0 until arr.length()).map { android.util.Base64.decode(arr.getString(it), android.util.Base64.DEFAULT) } } ?: emptyList(),
                        visionTokens = a.optInt("visionTokens", 0).takeIf { it > 0 },
                    ), object : NativeLlm.Sink {
                        override fun delta(kind: String, text: String) = token(req, kind, text)
                        override fun done(stats: String?, stopped: Boolean) {
                            flushTokens(); main.post { act.keepScreenOn(false) }
                            ok(id, JSONObject().put("stats", stats ?: JSONObject.NULL).put("stopped", stopped))
                        }
                        override fun error(msg: String) { flushTokens(); main.post { act.keepScreenOn(false) }; fail(id, msg) }
                    })
                }
                "web.fetch" -> fetcher.fetch(a) { r -> r.fold({ ok(id, it) }, { fail(id, it.message ?: it.toString()) }) }
                "llm.cancel" -> { llm.cancel(); ok(id) }
                "llm.reset" -> { llm.resetConversation(); ok(id) }
                "llm.unload" -> llm.unload { ok(id) }
                "file.save" -> {
                    val where = FileSaver.save(act, a.getString("name"), a.optString("mime", "text/plain"),
                        if (a.has("text")) a.getString("text") else null, if (a.has("b64")) a.getString("b64") else null)
                    ok(id, where)
                }
                "clip.copy" -> {
                    act.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Nebula", a.getString("text")))
                    ok(id)
                }
                "time" -> {   // the phone's own clock, timezone and 12/24h preference, read fresh for every message
                    val tz = java.util.TimeZone.getDefault(); val now = System.currentTimeMillis()
                    ok(id, JSONObject().put("now", now).put("tz", tz.id).put("offsetMin", tz.getOffset(now) / 60000)
                        .put("is24h", android.text.format.DateFormat.is24HourFormat(act))
                        .put("autoTime", android.provider.Settings.Global.getInt(act.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1) == 1))
                }
                "diag" -> ok(id, act.diagnostics())
                "diag.reset" -> { act.guard.reset(); ok(id) }
                "screen.keepOn" -> { act.keepScreenOn(a.optBoolean("on")); ok(id) }
                "open.external" -> {
                    val u = Uri.parse(a.getString("url"))
                    if (u.scheme == "https" || u.scheme == "http") act.startActivity(Intent(Intent.ACTION_VIEW, u))
                    ok(id)
                }
                "prefs.get" -> ok(id, JSONObject().put("gpuMode", prefs.gpuMode).put("hfToken", prefs.hfToken.isNotBlank()).put("braveKey", prefs.braveKey.isNotBlank()).put("lock", prefs.lock)
                    .put("secure", prefs.secure).put("gpu", prefs.gpu).put("spec", prefs.speculative).put("canLock", act.canLock()))
                "prefs.set" -> {
                    if (a.has("hfToken")) prefs.hfToken = a.getString("hfToken")
                    if (a.has("braveKey")) prefs.braveKey = a.getString("braveKey")
                    if (a.has("lock")) prefs.lock = a.getBoolean("lock")
                    if (a.has("secure")) { prefs.secure = a.getBoolean("secure"); act.applySecure() }
                    if (a.has("gpu")) prefs.gpu = a.getBoolean("gpu")
                    if (a.has("gpuMode")) prefs.gpuMode = a.getString("gpuMode").takeIf { it in setOf("auto", "gpu", "cpu") } ?: "auto"
                    if (a.has("resetMemKills")) act.guard.reset()
                    if (a.has("spec")) prefs.speculative = a.getBoolean("spec")
                    ok(id)
                }
                else -> fail(id, "unknown op $op")
            }
        } catch (t: Throwable) {
            fail(id, t.message ?: t.toString())
        }
    }
}
