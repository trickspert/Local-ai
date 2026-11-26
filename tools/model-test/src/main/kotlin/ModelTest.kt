package app.nebula.ai

import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * usage: model-test <model.litertlm> [prompt…]
 * Loads the model through NativeLlm exactly like the app (GPU is unavailable here, so it lands on CPU),
 * streams each prompt and reports: load time, backend, whether chunks are deltas, thought-channel text,
 * tok/s, and the full answer.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "serve") return serve(File(args[1]), args.getOrNull(2)?.toInt() ?: 8765)
    val model = File(args[0])
    val prompts = args.drop(1).ifEmpty { listOf("Reply with one short sentence: what are you?") }
    val llm = NativeLlm(File(System.getProperty("java.io.tmpdir"), "nebula-test"), warn = { m, t -> System.err.println("warn: $m: ${t?.message}") }, trail = { e, m, b, d -> println("TRAIL $e $m $b $d") })
    val t0 = System.nanoTime()
    val loaded = CountDownLatch(1); var backend = "?"; var loadErr: Throwable? = null
    val spec = System.getenv("NEBULA_SPEC") == "1"
    val ctx = System.getenv("NEBULA_CTX")?.toIntOrNull() ?: 4096
    llm.load(model.nameWithoutExtension, model, ctx, preferGpu = false, speculative = spec,
        progress = { println("  … $it") }, result = { r -> r.onSuccess { backend = it }.onFailure { loadErr = it }; loaded.countDown() }, cpuSpeculative = spec, wantVision = System.getenv("NEBULA_VISION") == "1", template = System.getenv("NEBULA_TEMPLATE"))
    loaded.await()
    loadErr?.let { println("RESULT load=FAIL ${it.message}"); System.exit(2) }
    println("RESULT load=OK vision=${llm.hasVision} maxVisionTokens=${llm.maxVisionTokens} backend=$backend seconds=${"%.1f".format((System.nanoTime() - t0) / 1e9)}")
    for ((i, p) in prompts.withIndex()) {
        val done = CountDownLatch(1)
        val chunks = mutableListOf<String>(); val thought = StringBuilder(); var stats: String? = null; var err: String? = null
        // IMG:<file>[@<visionTokens>]:<question> sends an image with the question
        val img = Regex("^IMG:([^@:]+)(?:@(\\d+))?:(.*)$", RegexOption.DOT_MATCHES_ALL).find(p)
        val images = img?.let { it.groupValues[1].split("+").map { f -> File(f).readBytes() } } ?: emptyList()
        val budget = img?.groupValues?.get(2)?.toIntOrNull()
        val question = img?.groupValues?.get(3) ?: p
        val think = question.startsWith("THINK:")   // prefix a prompt with THINK: to run it with thinking on
        llm.chat(NativeLlm.ChatReq(system = "You are a helpful assistant.", history = emptyList(), user = question.removePrefix("THINK:").trim(), think = think, images = images, visionTokens = budget,
            temperature = 0.0, topP = 0.95, topK = 1, maxTokens = 400, reuse = false), object : NativeLlm.Sink {
            override fun delta(kind: String, text: String) { if (kind == "think") thought.append(text) else chunks += text }
            override fun done(stats0: String?, stopped: Boolean) { stats = stats0; done.countDown() }
            override fun error(msg: String) { err = msg; done.countDown() }
        })
        done.await()
        val text = chunks.joinToString("")
        // if chunks were cumulative, each would start with everything before it
        val cumulative = chunks.size > 2 && chunks.zipWithNext().count { (a, b) -> b.startsWith(a) && a.length > 3 } > chunks.size / 2
        println("RESULT prompt=$i think=$think thought=\"${thought.toString().take(160).replace("\n"," ")}\" chunks=${chunks.size} cumulative=$cumulative thoughtChars=${thought.length} stats=$stats err=$err")
        if (System.getenv("NEBULA_CHUNKS") == "1") println("CHUNKS: " + chunks.joinToString("|"))
        val t1 = System.nanoTime()
        println("PROMPT: ${if (img != null) "[image ${img.groupValues[1].split("+").joinToString("+") { File(it).name }} budget=${budget ?: "default"}] " else ""}$question\nANSWER: ${text.trim().replace("\n", "\n        ")}\n")
    }
    // peak resident memory of this process (weights + KV cache + buffers), the number the phone's memory killer sees
    File("/proc/self/status").readLines().filter { it.startsWith("VmHWM") || it.startsWith("VmRSS") }.forEach { println("MEM $it") }
    val un = CountDownLatch(1); llm.unload { un.countDown() }; un.await()
    System.exit(0)
}
