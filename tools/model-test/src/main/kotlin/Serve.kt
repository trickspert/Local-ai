package app.nebula.ai

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * `model-test serve <model.litertlm> [port]`: exposes the app's real NativeLlm and WebFetch over HTTP so the
 * UI's research pipeline can be driven end to end from a desktop browser test.
 *   POST /chat  {system, history:[{role,content}], user, think, temperature, topP, maxTokens, reuse} → NDJSON stream
 *   POST /fetch {url, method?, body?, …}  → WebFetch result JSON
 */
fun serve(model: File, port: Int) {
    val llm = NativeLlm(File(System.getProperty("java.io.tmpdir"), "nebula-test"), warn = { m, t -> System.err.println("warn: $m: ${t?.message}") }, trail = { e, m, b, d -> println("TRAIL $e $m $b $d") })
    // no DNS in the test container (proxy only): pretend every host is a public address; isPublic() itself is unit-tested
    val web = WebFetch(resolve = { h -> arrayOf(InetAddress.getByAddress(h, byteArrayOf(93.toByte(), 184.toByte(), 215.toByte(), 14.toByte()))) })
    val ready = CountDownLatch(1)
    llm.load(model.nameWithoutExtension, model, 8192, preferGpu = false, speculative = true, progress = { println("  … $it") },
        result = { r -> println("load: $r"); ready.countDown() })
    ready.await()
    val srv = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    srv.executor = Executors.newFixedThreadPool(8)
    srv.createContext("/fetch") { ex ->
        val a = JSONObject(ex.requestBody.readBytes().decodeToString())
        val done = CountDownLatch(1); var out = JSONObject()
        web.fetch(a) { r -> out = r.getOrElse { JSONObject().put("error", it.message ?: it.toString()) }; done.countDown() }
        done.await()
        val b = out.toString().toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }
    srv.createContext("/chat") { ex ->
        val a = JSONObject(ex.requestBody.readBytes().decodeToString())
        val h = a.optJSONArray("history")
        val turns = (0 until (h?.length() ?: 0)).map { h!!.getJSONObject(it) }.map { t -> NativeLlm.Turn(t.getString("role"), t.getString("content"),
            t.optJSONArray("images")?.let { arr -> (0 until arr.length()).map { j -> java.util.Base64.getMimeDecoder().decode(arr.getString(j)) } } ?: emptyList()) }
        ex.responseHeaders.add("Content-Type", "application/x-ndjson"); ex.sendResponseHeaders(200, 0)
        val os = ex.responseBody; val done = CountDownLatch(1)
        fun line(j: JSONObject) = synchronized(os) { os.write((j.toString() + "\n").toByteArray()); os.flush() }
        println("chat: system=${a.optString("system").length} chars, user=${a.getString("user").length} chars, history=${turns.size} (photos ${turns.sumOf { it.images.size }}), reuse=${a.optBoolean("reuse")}, images=${a.optJSONArray("images")?.length() ?: 0}")
        a.optJSONArray("images")?.let { arr -> for (i in 0 until arr.length()) File(System.getProperty("java.io.tmpdir"), "nebula-sent-$i.jpg").writeBytes(java.util.Base64.getMimeDecoder().decode(arr.getString(i))) }
        llm.chat(NativeLlm.ChatReq(a.optString("system"), turns, a.getString("user"), a.optBoolean("think"), a.optDouble("temperature", .7),
            a.optDouble("topP", .95), a.optInt("topK", 40), a.optInt("maxTokens", 1024), a.optBoolean("reuse"),
            images = a.optJSONArray("images")?.let { arr -> (0 until arr.length()).map { java.util.Base64.getMimeDecoder().decode(arr.getString(it)) } } ?: emptyList(),
            visionTokens = a.optInt("visionTokens", 0).takeIf { it > 0 }), object : NativeLlm.Sink {
            override fun delta(kind: String, text: String) = line(JSONObject().put("kind", kind).put("t", text))
            override fun done(stats: String?, stopped: Boolean) { line(JSONObject().put("done", true).put("stats", stats ?: "").put("stopped", stopped)); done.countDown() }
            override fun error(msg: String) { line(JSONObject().put("error", msg)); done.countDown() }
        })
        done.await(); os.close()
    }
    srv.createContext("/load") { ex ->   // same as the app's llm.load: {vision}
        val a = JSONObject(ex.requestBody.readBytes().decodeToString())
        val done = CountDownLatch(1); var out = JSONObject()
        llm.load(model.nameWithoutExtension, model, 8192, preferGpu = false, speculative = false, progress = { println("  … $it") },
            result = { r -> out = r.fold({ JSONObject().put("backend", it).put("vision", llm.hasVision).put("maxVisionTokens", llm.maxVisionTokens).put("visionError", llm.visionError ?: JSONObject.NULL) },
                                         { JSONObject().put("error", it.message) }); done.countDown() },
            wantVision = a.optBoolean("vision", false), template = a.optString("template", "").ifBlank { null })
        done.await(); println("load(vision=${a.optBoolean("vision")}, template=${a.optString("template")}): $out")
        val b = out.toString().toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }
    srv.createContext("/info") { ex -> val b = JSONObject().put("vision", llm.hasVision).put("maxVisionTokens", llm.maxVisionTokens).put("backend", llm.backend).toString().toByteArray()
        ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
    srv.start(); println("SERVING on http://127.0.0.1:$port")
}
