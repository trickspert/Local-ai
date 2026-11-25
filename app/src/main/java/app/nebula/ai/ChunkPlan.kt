package app.nebula.ai

/** Pure helpers for ranged downloads, kept free of Android types so they run in JVM unit tests. */
object ChunkPlan {
    const val CHUNK: Long = 16L * 1024 * 1024

    fun count(total: Long, chunk: Long = CHUNK): Int {
        require(total > 0 && chunk > 0)
        return ((total + chunk - 1) / chunk).toInt()
    }

    /** Inclusive byte range [first, last] of chunk [i]. */
    fun range(i: Int, total: Long, chunk: Long = CHUNK): LongRange {
        val from = i * chunk
        require(i >= 0 && from < total) { "chunk $i out of range for $total bytes" }
        return from..minOf(total, from + chunk) - 1
    }

    fun bytesDone(done: Collection<Int>, total: Long, chunk: Long = CHUNK): Long =
        done.sumOf { range(it, total, chunk).let { r -> r.last - r.first + 1 } }

    /** Parses the total from `Content-Range: bytes 0-0/12345`. Returns null for `*` or junk. */
    fun totalFromContentRange(h: String?): Long? {
        if (h == null) return null
        val m = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+)\s*$""", RegexOption.IGNORE_CASE).find(h) ?: return null
        return m.groupValues[3].toLongOrNull()?.takeIf { it > 0 }
    }

    /** Auth headers (your HF token) are only ever sent to Hugging Face itself, never to CDNs it redirects to. */
    fun mayCarryAuth(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "huggingface.co" || h == "hf.co"
    }

    /** Encodes the set of finished chunks for the resume file. */
    fun encode(done: Set<Int>): String = done.sorted().joinToString(",")
    fun decode(s: String?): MutableSet<Int> =
        s.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.toMutableSet()
}
