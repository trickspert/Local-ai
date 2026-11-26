package app.nebula.ai

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64

/** App-private settings that never reach the web page's storage, chat exports or settings backups. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("nebula.private", Context.MODE_PRIVATE)
    var hfToken: String
        get() = sp.getString("hfToken", "") ?: ""
        set(v) = sp.edit().putString("hfToken", v.trim()).apply()
    var braveKey: String   // optional: your own Brave Search API key for the research agent
        get() = sp.getString("braveKey", "") ?: ""
        set(v) = sp.edit().putString("braveKey", v.trim()).apply()
    var lock: Boolean
        get() = sp.getBoolean("lock", false)
        set(v) = sp.edit().putBoolean("lock", v).apply()
    var secure: Boolean
        get() = sp.getBoolean("secure", false)
        set(v) = sp.edit().putBoolean("secure", v).apply()
    /** where Gemma runs: "auto" (GPU, moves a model to CPU after Android kills the app for memory), "gpu", "cpu" */
    var gpuMode: String
        get() = sp.getString("gpuMode", null) ?: if (sp.getBoolean("gpu", true)) "auto" else "cpu"
        set(v) = sp.edit().putString("gpuMode", v).apply()
    var gpu: Boolean
        get() = sp.getBoolean("gpu", true)
        set(v) = sp.edit().putBoolean("gpu", v).apply()
    var speculative: Boolean
        // off by default: on some phone GPUs the speculative (MTP) path garbles multi-digit numbers (e.g. "202026").
        // New key so phones that had the old default (on) switch to exact output.
        get() = sp.getBoolean("spec2", false)
        set(v) = sp.edit().putBoolean("spec2", v).apply()
}

/**
 * Crash guard storage. [begin] is a synchronous commit (it must hit disk before the native call that may kill us);
 * [checkOnStart] turns a leftover "pending" step from a dead process into a bad key that LoadPlan skips.
 */
class CrashGuard(ctx: Context) : NativeLlm.Guard {
    private val sp = ctx.getSharedPreferences("nebula.guard", Context.MODE_PRIVATE)
    override fun isBad(key: String) = key in (sp.getStringSet("bad", emptySet()) ?: emptySet())
    override fun begin(key: String) { sp.edit().putString("pending", key).putLong("pendingAt", System.currentTimeMillis()).commit() }
    override fun end() { sp.edit().remove("pending").commit() }
    /** Call once per process start. Returns the step that crashed last time, or null. A low-memory kill is not
     *  the setup's fault (the GPU path needs more RAM), so it isn't marked bad; memory kills are counted instead. */
    fun checkOnStart(lowMemoryKill: Boolean = false): String? {
        val p = sp.getString("pending", null) ?: return null
        if (lowMemoryKill) { sp.edit().remove("pending").commit(); return p }
        val bad = (sp.getStringSet("bad", emptySet()) ?: emptySet()) + p
        sp.edit().putStringSet("bad", bad).remove("pending")
            .putString("lastCrash", p).putLong("lastCrashAt", sp.getLong("pendingAt", System.currentTimeMillis())).commit()
        return p
    }
    fun bad(): Set<String> = sp.getStringSet("bad", emptySet()) ?: emptySet()
    fun lastCrash(): Pair<String, Long>? = sp.getString("lastCrash", null)?.let { it to sp.getLong("lastCrashAt", 0) }
    fun reset() { sp.edit().clear().commit() }
    fun memKills(id: String) = sp.getInt("memKills:$id", 0)
    fun addMemKill(id: String) { sp.edit().putInt("memKills:$id", memKills(id) + 1).commit() }
    fun allMemKills(): Map<String, Int> = sp.all.filterKeys { it.startsWith("memKills:") }.mapKeys { it.key.removePrefix("memKills:") }.mapValues { (it.value as? Int) ?: 0 }
    var memHandledAt: Long
        get() = sp.getLong("memHandledAt", 0)
        set(v) { sp.edit().putLong("memHandledAt", v).commit() }
    var rendererDiedAt: Long
        get() = sp.getLong("rendererDiedAt", 0)
        set(v) { sp.edit().putLong("rendererDiedAt", v).commit() }
}

/**
 * Breadcrumbs: the last steps the model engine took, each with free RAM and this app's memory use, written
 * straight to disk. When Android kills the app, Settings → Diagnostics shows exactly what it was doing.
 * Line format: time ⇥ event ⇥ model ⇥ backend ⇥ availMB ⇥ rssMB ⇥ detail
 */
object Trail {
    private const val KEEP = 60
    @Synchronized fun mark(ctx: Context, event: String, model: String?, backend: String?, detail: String = "") {
        runCatching {
            val mi = android.app.ActivityManager.MemoryInfo().also { ctx.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
            val rss = java.io.File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS") }?.filter { it.isDigit() }?.toLongOrNull()?.div(1024) ?: -1
            val f = java.io.File(ctx.filesDir, "trail.txt")
            val line = listOf(System.currentTimeMillis(), event, model ?: "", backend ?: "", mi.availMem / 1048576, rss, detail.replace(Regex("[\t\n]"), " ").take(120)).joinToString("\t")
            val lines = (if (f.exists()) f.readLines() else emptyList()).takeLast(KEEP - 1) + line
            f.writeText(lines.joinToString("\n") + "\n")
        }
    }
    fun lines(ctx: Context): List<List<String>> = runCatching {
        java.io.File(ctx.filesDir, "trail.txt").readLines().map { it.split("\t") }.filter { it.size >= 7 }
    }.getOrDefault(emptyList())
    /** Model + backend that was loaded or running at the end of the trail (before the app died), if any. */
    fun lastModel(ctx: Context): Pair<String, String>? {
        for (l in lines(ctx).asReversed()) {
            if (l[1] == "unload") return null
            if (l[1].startsWith("load.ok") || l[1].startsWith("chat") || l[1] == "load.try") return l[2] to l[3]
        }
        return null
    }
}

/** Saves a file to the public Downloads/Nebula folder (MediaStore, no storage permission needed). */
object FileSaver {
    fun save(ctx: Context, name: String, mime: String, text: String?, base64: String?): String {
        val clean = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").take(120).ifBlank { "nebula.txt" }
        val bytes = base64?.let { Base64.decode(it, Base64.DEFAULT) } ?: (text ?: "").toByteArray()
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, clean)
            put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Nebula")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("couldn't create the file")
        try {
            cr.openOutputStream(uri)?.use { it.write(bytes) } ?: error("couldn't open the file")
            cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) { cr.delete(uri, null, null); throw t }
        return "Downloads/Nebula/$clean"
    }
}
