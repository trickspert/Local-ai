package app.nebula.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Native model downloads into app-private storage (filesDir/models, not readable by other apps).
 * Several ranged connections at once, every finished 16 MB piece is recorded, so a killed app,
 * a reboot or a dropped network resumes where it stopped. Runs under a foreground service.
 */
object Downloads {
    data class Progress(
        val id: String, val name: String, val done: Long, val total: Long,
        val speed: Double, val state: String, val error: String? = null,
    ) {
        fun json(): JSONObject = JSONObject().put("id", id).put("name", name).put("done", done)
            .put("total", total).put("speed", speed).put("state", state).put("error", error ?: JSONObject.NULL)
    }

    private const val LANES = 4
    private const val MAX_TRIES = 5
    private val listeners = CopyOnWriteArraySet<(Progress) -> Unit>()
    private val jobs = ConcurrentHashMap<String, Job>()

    fun addListener(l: (Progress) -> Unit) { listeners += l }
    fun removeListener(l: (Progress) -> Unit) { listeners -= l }
    fun active(): List<Progress> = jobs.values.map { it.snapshot() }
    fun isActive(id: String) = jobs.containsKey(id)

    fun dir(ctx: Context) = File(ctx.filesDir, "models").apply { mkdirs() }
    fun modelFile(ctx: Context, id: String) = File(dir(ctx), "${safe(id)}.litertlm")
    private fun partFile(ctx: Context, id: String) = File(dir(ctx), "${safe(id)}.part")
    private fun metaFile(ctx: Context, id: String) = File(dir(ctx), "${safe(id)}.meta")
    private fun safe(id: String): String {
        require(Regex("^[A-Za-z0-9._-]{1,80}$").matches(id) && !id.startsWith(".")) { "bad model id" }
        return id
    }

    /** Status of every model file the app holds, for the Models screen. */
    fun list(ctx: Context): JSONArray {
        val out = JSONArray()
        dir(ctx).listFiles()?.forEach { f ->
            when (f.extension) {
                "litertlm" -> out.put(JSONObject().put("id", f.nameWithoutExtension).put("done", true)
                    .put("size", f.length()).put("name", readMeta(ctx, f.nameWithoutExtension).getProperty("name", "")))
                "meta" -> {
                    val id = f.nameWithoutExtension
                    if (!modelFile(ctx, id).exists()) {
                        val m = readMeta(ctx, id)
                        val total = m.getProperty("total")?.toLongOrNull() ?: 0L
                        val got = if (total > 0) ChunkPlan.bytesDone(ChunkPlan.decode(m.getProperty("done")), total) else 0L
                        out.put(JSONObject().put("id", id).put("done", false).put("size", total).put("got", got)
                            .put("active", isActive(id)))
                    }
                }
            }
        }
        return out
    }

    fun delete(ctx: Context, id: String) {
        jobs[id]?.cancel()
        modelFile(ctx, id).delete(); partFile(ctx, id).delete(); metaFile(ctx, id).delete()
    }

    fun cancel(id: String) { jobs[id]?.cancel() }

    /** Starts (or resumes) a download. Returns false if one is already running for [id]. */
    fun start(ctx: Context, id: String, url: String, name: String, token: String?): Boolean {
        safe(id)
        val app = ctx.applicationContext
        val job = Job(app, id, url, name, token)
        if (jobs.putIfAbsent(id, job) != null) return false
        DownloadService.ensureRunning(app)
        Thread({ job.runDownload() }, "dl-$id").start()
        return true
    }

    /** Copies a model the user picked (Storage Access Framework) into private storage. */
    fun import(ctx: Context, id: String, uri: Uri): Boolean {
        safe(id)
        val app = ctx.applicationContext
        val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "model.litertlm"
        val job = Job(app, id, uri.toString(), name, null)
        if (jobs.putIfAbsent(id, job) != null) return false
        DownloadService.ensureRunning(app)
        Thread({ job.runImport(uri) }, "import-$id").start()
        return true
    }

    private fun readMeta(ctx: Context, id: String) = Properties().apply {
        val f = metaFile(ctx, id); if (f.exists()) runCatching { f.inputStream().use { load(it) } }
    }

    private fun writeMeta(ctx: Context, id: String, p: Properties) {
        val f = metaFile(ctx, id); val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { p.store(it, null) }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun emit(p: Progress) = listeners.forEach { runCatching { it(p) } }

    private class Cancelled : IOException("cancelled")

    private class Job(val ctx: Context, val id: String, val url: String, val name: String, val token: String?) {
        val userStop = AtomicBoolean(false)   // the user tapped Cancel/pause
        val stop = AtomicBoolean(false)       // any reason to stop now (user, or another lane failed)
        val bytes = AtomicLong(0)
        @Volatile var total = 0L
        @Volatile var state = "starting"
        @Volatile var speed = 0.0
        private val open = CopyOnWriteArraySet<HttpURLConnection>()
        private val metaLock = Any()

        fun snapshot() = Progress(id, name, bytes.get(), total, speed, state)
        fun cancel() { userStop.set(true); abortAll() }
        fun abortAll() { stop.set(true); open.forEach { runCatching { it.disconnect() } } }

        private fun connect(target: String, range: String?): HttpURLConnection {
            var u = URL(target)
            repeat(10) {
                if (u.protocol != "https") throw IOException("refusing non-HTTPS download URL")
                val c = u.openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false   // follow by hand so the token never leaves huggingface.co
                c.connectTimeout = 20_000; c.readTimeout = 45_000
                c.setRequestProperty("User-Agent", "Nebula-Android/${BuildConfig.VERSION_NAME}")
                c.setRequestProperty("Accept-Encoding", "identity")
                if (range != null) c.setRequestProperty("Range", range)
                if (!token.isNullOrBlank() && ChunkPlan.mayCarryAuth(u.host)) c.setRequestProperty("Authorization", "Bearer $token")
                open += c
                val code = c.responseCode
                if (code in 301..308 && code != 304) {
                    val loc = c.getHeaderField("Location"); c.disconnect(); open -= c
                    if (loc.isNullOrBlank()) throw IOException("redirect without Location")
                    u = URL(u, loc); return@repeat
                }
                return c
            }
            throw IOException("too many redirects")
        }

        private fun httpError(code: Int) = IOException(when (code) {
            401, 403 -> "HTTP $code: this model needs a Hugging Face token (Settings → Privacy) or license acceptance"
            404 -> "HTTP 404: file not found on the server"
            416 -> "HTTP 416: server rejected the byte range"
            else -> "HTTP $code"
        })

        private fun reporter(): Thread = Thread {
            var lastB = bytes.get(); var lastT = System.nanoTime()
            while (!stop.get() && state != "done" && state != "error") {
                try { Thread.sleep(500) } catch (_: InterruptedException) { break }
                val b = bytes.get(); val t = System.nanoTime()
                val inst = (b - lastB) / ((t - lastT) / 1e9).coerceAtLeast(0.05)
                speed = if (speed == 0.0) inst else speed * 0.7 + inst * 0.3
                lastB = b; lastT = t
                emit(snapshot())
            }
        }.apply { isDaemon = true; name = "dl-report-$id" }

        private fun finish(state: String, err: String? = null) {
            this.state = state
            jobs.remove(id)
            emit(Progress(id, name, bytes.get(), total, speed, state, err))
            DownloadService.refresh(ctx)
        }

        fun runDownload() {
            val rep = reporter()
            try {
                val part = partFile(ctx, id); val dest = modelFile(ctx, id)
                if (dest.exists()) { total = dest.length(); bytes.set(total); finish("done"); return }

                // probe: one byte, tells us size and whether ranges work
                val probe = connect(url, "bytes=0-0")
                val code = probe.responseCode
                val ranged = code == 206
                val size = if (ranged) ChunkPlan.totalFromContentRange(probe.getHeaderField("Content-Range"))
                           else probe.getHeaderField("Content-Length")?.toLongOrNull()
                probe.disconnect(); open -= probe
                if (code != 200 && code != 206) throw httpError(code)
                if (size == null || size <= 0) throw IOException("server didn't report the file size")
                total = size

                val meta = readMeta(ctx, id)
                val sameFile = meta.getProperty("url") == url && meta.getProperty("total")?.toLongOrNull() == size && part.exists()
                val done: MutableSet<Int> = if (sameFile && ranged) ChunkPlan.decode(meta.getProperty("done")) else mutableSetOf()
                if (!sameFile) part.delete()
                bytes.set(if (ranged) ChunkPlan.bytesDone(done, size) else 0L)

                val need = size - bytes.get()
                val free = dir(ctx).usableSpace
                if (free < need + 256L * 1024 * 1024)
                    throw IOException("Not enough space: need ${fmt(need)}, have ${fmt(free)} free")

                val m = Properties().apply { setProperty("url", url); setProperty("total", size.toString()); setProperty("name", name) }
                state = "downloading"; rep.start()

                if (ranged) {
                    RandomAccessFile(part, "rw").use { raf ->
                        if (raf.length() != size) raf.setLength(size)
                        val ch = raf.channel
                        val queue = ConcurrentLinkedQueue((0 until ChunkPlan.count(size)).filter { it !in done })
                        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
                        val lanes = (1..minOf(LANES, maxOf(1, queue.size))).map {
                            Thread {
                                val buf = ByteBuffer.allocateDirect(256 * 1024)
                                try {
                                    while (!stop.get()) {
                                        val i = queue.poll() ?: break
                                        fetchChunk(i, size, ch, buf)
                                        synchronized(metaLock) {
                                            done += i
                                            m.setProperty("done", ChunkPlan.encode(done)); writeMeta(ctx, id, m)
                                        }
                                    }
                                } catch (t: Throwable) {
                                    if (t !is Cancelled) failure.compareAndSet(null, t)
                                    abortAll()   // stop the other lanes; finished pieces stay recorded
                                }
                            }.apply { start() }
                        }
                        lanes.forEach { it.join() }
                        ch.force(false)
                        if (userStop.get()) throw Cancelled()
                        failure.get()?.let { throw it }
                        if (stop.get()) throw Cancelled()
                    }
                    if (done.size != ChunkPlan.count(size)) throw IOException("download incomplete")
                } else {
                    // server without range support: one stream, no resume
                    writeMeta(ctx, id, m)
                    val c = connect(url, null)
                    if (c.responseCode != 200) throw httpError(c.responseCode)
                    c.inputStream.use { inp -> part.outputStream().use { out ->
                        val b = ByteArray(256 * 1024)
                        while (true) {
                            if (stop.get()) throw Cancelled()
                            val n = inp.read(b); if (n < 0) break
                            out.write(b, 0, n); bytes.addAndGet(n.toLong())
                        }
                    } }
                    if (part.length() != size) throw IOException("download stopped early (${fmt(part.length())} of ${fmt(size)})")
                }

                if (part.length() != size) throw IOException("size mismatch after download")
                if (!part.renameTo(dest)) throw IOException("couldn't finalize the model file")
                writeMeta(ctx, id, Properties().apply { setProperty("name", name); setProperty("total", size.toString()) })
                bytes.set(size); finish("done")
            } catch (c: Cancelled) {
                finish("paused")
            } catch (t: Throwable) {
                if (userStop.get()) finish("paused") else finish("error", t.message ?: t.toString())
            } finally { rep.interrupt() }
        }

        private fun fetchChunk(i: Int, size: Long, ch: java.nio.channels.FileChannel, buf: ByteBuffer) {
            val r = ChunkPlan.range(i, size)
            val want = r.last - r.first + 1
            var attempt = 0
            while (true) {
                if (stop.get()) throw Cancelled()
                var got = 0L
                try {
                    val c = connect(url, "bytes=${r.first}-${r.last}")
                    try {
                        if (c.responseCode != 206) throw httpError(c.responseCode)
                        c.inputStream.use { inp ->
                            val arr = ByteArray(buf.capacity())
                            while (true) {
                                if (stop.get()) throw Cancelled()
                                val n = inp.read(arr); if (n < 0) break
                                if (got + n > want) throw IOException("server sent more than requested")
                                buf.clear(); buf.put(arr, 0, n); buf.flip()
                                var pos = r.first + got
                                while (buf.hasRemaining()) pos += ch.write(buf, pos)
                                got += n; bytes.addAndGet(n.toLong())
                            }
                        }
                    } finally { c.disconnect(); open -= c }
                    if (got != want) throw IOException("piece $i came back short ($got of $want bytes)")
                    return
                } catch (e: Cancelled) { bytes.addAndGet(-got); throw e
                } catch (e: IOException) {
                    bytes.addAndGet(-got)
                    if (stop.get()) throw Cancelled()
                    if (++attempt >= MAX_TRIES || e.message?.startsWith("HTTP 4") == true) throw e
                    Thread.sleep(800L * attempt)   // flaky mobile network: back off, retry this piece
                }
            }
        }

        fun runImport(uri: Uri) {
            val rep = reporter()
            try {
                val part = partFile(ctx, id); val dest = modelFile(ctx, id)
                val size = ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                total = maxOf(size, 0L)
                if (size > 0 && dir(ctx).usableSpace < size + 256L * 1024 * 1024) throw IOException("Not enough space for ${fmt(size)}")
                state = "importing"; rep.start()
                ctx.contentResolver.openInputStream(uri)?.use { inp -> part.outputStream().use { out ->
                    val b = ByteArray(1 shl 20)
                    while (true) {
                        if (stop.get()) throw Cancelled()
                        val n = inp.read(b); if (n < 0) break
                        out.write(b, 0, n); bytes.addAndGet(n.toLong())
                    }
                } } ?: throw IOException("couldn't open the file")
                if (size > 0 && part.length() != size) throw IOException("copy incomplete")
                dest.delete()
                if (!part.renameTo(dest)) throw IOException("couldn't finalize the model file")
                total = dest.length()
                writeMeta(ctx, id, Properties().apply { setProperty("name", name); setProperty("total", total.toString()) })
                finish("done")
            } catch (c: Cancelled) { partFile(ctx, id).delete(); finish("paused")
            } catch (t: Throwable) { partFile(ctx, id).delete(); finish("error", t.message ?: t.toString())
            } finally { rep.interrupt() }
        }
    }

    fun fmt(n: Long): String = when {
        n >= 1_000_000_000 -> "%.2f GB".format(n / 1e9)
        n >= 1_000_000 -> "%.0f MB".format(n / 1e6)
        else -> "%.0f kB".format(n / 1e3)
    }
}
