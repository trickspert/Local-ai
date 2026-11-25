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
