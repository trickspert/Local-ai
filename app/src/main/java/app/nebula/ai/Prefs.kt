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
    /** Call once per process start. Returns the step that crashed last time, or null. */
    fun checkOnStart(): String? {
        val p = sp.getString("pending", null) ?: return null
        val bad = (sp.getStringSet("bad", emptySet()) ?: emptySet()) + p
        sp.edit().putStringSet("bad", bad).remove("pending")
            .putString("lastCrash", p).putLong("lastCrashAt", sp.getLong("pendingAt", System.currentTimeMillis())).commit()
        return p
    }
    fun bad(): Set<String> = sp.getStringSet("bad", emptySet()) ?: emptySet()
    fun lastCrash(): Pair<String, Long>? = sp.getString("lastCrash", null)?.let { it to sp.getLong("lastCrashAt", 0) }
    fun reset() { sp.edit().clear().commit() }
    var rendererDiedAt: Long
        get() = sp.getLong("rendererDiedAt", 0)
        set(v) { sp.edit().putLong("rendererDiedAt", v).commit() }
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
