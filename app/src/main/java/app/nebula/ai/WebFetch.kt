package app.nebula.ai

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.nio.charset.Charset
import java.util.concurrent.Executors

/**
 * The research agent's network layer. Pages and search engines are fetched natively, so the page's
 * CORS rules don't apply and no third-party reader proxy sees what you research. No cookies are kept.
 * Only public http(s) hosts are allowed: a web page can't steer the agent into your LAN or router.
 */
class WebFetch(
    private val braveKey: () -> String = { "" },
    private val resolve: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },   // injectable for the desktop test (no DNS there)
) {
    private val pool = Executors.newFixedThreadPool(6) { r -> Thread(r, "web").apply { isDaemon = true } }

    fun fetch(a: JSONObject, done: (Result<JSONObject>) -> Unit) {
        pool.execute { done(runCatching { get(a) }) }
    }

    private fun get(a: JSONObject): JSONObject {
        var url = URL(a.getString("url"))
        val method = a.optString("method", "GET").uppercase()
        val body = if (a.has("body")) a.getString("body") else null
        val maxBytes = a.optInt("maxBytes", 1_500_000).coerceIn(10_000, 4_000_000)
        val timeout = a.optInt("timeoutMs", 12_000).coerceIn(2_000, 30_000)
        repeat(6) {
            checkPublic(url, resolve)
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = timeout; c.readTimeout = timeout
            c.useCaches = false
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept", a.optString("accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8"))
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            if (url.host == "api.search.brave.com") braveKey().takeIf { it.isNotBlank() }?.let { c.setRequestProperty("X-Subscription-Token", it) }
            if (method == "POST" && body != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", a.optString("contentType", "application/x-www-form-urlencoded"))
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            if (code in 301..308 && code != 304) {
                val loc = c.getHeaderField("Location"); c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("redirect without Location")
                url = URL(url, loc); return@repeat
            }
            val type = c.contentType ?: ""
            if (type.isNotEmpty() && !Regex("text|html|xml|json", RegexOption.IGNORE_CASE).containsMatchIn(type))
                { c.disconnect(); return JSONObject().put("status", code).put("url", url.toString()).put("type", type).put("text", "") }
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val bytes = ByteArrayOutputStream()
            stream?.use { s ->
                val buf = ByteArray(32 * 1024)
                while (bytes.size() < maxBytes) { val n = s.read(buf); if (n < 0) break; bytes.write(buf, 0, minOf(n, maxBytes - bytes.size())) }
            }
            c.disconnect()
            val raw = bytes.toByteArray()
            return JSONObject().put("status", code).put("url", url.toString()).put("type", type).put("text", String(raw, charsetOf(type, raw)))
        }
        throw IOException("too many redirects")
    }

    companion object {
        // a current mobile Chrome UA: search engines serve their light HTML to it
        const val UA = "Mozilla/5.0 (Linux; Android 16; SM-S938B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Mobile Safari/537.36"

        fun checkPublic(u: URL, resolve: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }) {
            if (u.protocol != "https" && u.protocol != "http") throw IOException("only http(s) links can be opened")
            val addrs = resolve(u.host)
            for (ad in addrs) if (!isPublic(ad)) throw IOException("${u.host} is a private/local address; the research agent only opens public sites")
        }

        fun isPublic(a: InetAddress): Boolean {
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return false
            val b = a.address
            if (a is Inet4Address) {
                val x = b[0].toInt() and 0xff; val y = b[1].toInt() and 0xff
                if (x == 100 && y in 64..127) return false          // carrier-grade NAT
                if (x == 0 || x >= 224) return false
            }
            if (a is Inet6Address && (b[0].toInt() and 0xfe) == 0xfc) return false   // unique-local fc00::/7
            return true
        }

        fun charsetOf(type: String, raw: ByteArray): Charset {
            val fromHeader = Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)
            val fromMeta = fromHeader ?: Regex("<meta[^>]+charset=[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)
                .find(String(raw, 0, minOf(raw.size, 4096), Charsets.ISO_8859_1))?.groupValues?.get(1)
            return runCatching { Charset.forName(fromMeta ?: "UTF-8") }.getOrDefault(Charsets.UTF_8)
        }
    }
}
