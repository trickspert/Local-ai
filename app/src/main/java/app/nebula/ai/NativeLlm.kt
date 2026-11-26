package app.nebula.ai

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.util.concurrent.Executors

/**
 * Gemma (and any .litertlm model) running natively through LiteRT-LM: GPU (OpenCL/ML Drift) with a
 * CPU (XNNPACK) fallback. One engine at a time; every call runs on one worker thread because the
 * runtime is not safe to drive from several threads.
 */
@OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
class NativeLlm(
    private val cacheDir: File,
    private val warn: (String, Throwable?) -> Unit = { _, _ -> },   // android.util.Log on the phone; plain stderr in the desktop test
) {
    data class Turn(val role: String, val text: String, val images: List<ByteArray> = emptyList())
    data class ChatReq(
        val system: String, val history: List<Turn>, val user: String, val think: Boolean,
        val temperature: Double, val topP: Double, val topK: Int, val maxTokens: Int, val reuse: Boolean,
        val images: List<ByteArray> = emptyList(),   // JPEG/PNG bytes for this turn (vision models)
        val visionTokens: Int? = null,               // per-image token budget: more = finer detail (small text), slower
    )
    interface Sink {
        fun delta(kind: String, text: String)
        fun done(stats: String?, stopped: Boolean)
        fun error(msg: String)
    }

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "litertlm").apply { priority = Thread.MAX_PRIORITY } }
    @Volatile private var engine: Engine? = null
    @Volatile private var conv: Conversation? = null
    @Volatile var modelId: String? = null; private set
    @Volatile var backend: String? = null; private set
    @Volatile var hasVision = false; private set
    @Volatile var maxVisionTokens = 0; private set   // largest per-image budget the file allows (0 = unknown)
    @Volatile private var cancelled = false

    /** Loads [file]; tries GPU (+speculative decoding) → GPU → CPU, each with the vision encoder when the file has one
     *  (and once more without it if vision is what fails). Returns the backend that worked; see [hasVision]. */
    fun load(id: String, file: File, maxTokens: Int, preferGpu: Boolean, speculative: Boolean,
             progress: (String) -> Unit, result: (Result<String>) -> Unit, cpuSpeculative: Boolean = false) {
        exec.execute {
            result(runCatching {
                closeAll()
                require(file.exists() && file.length() > 0) { "model file is missing; download it again" }
                runCatching { ExperimentalFlags.enableBenchmark = true }
                // does this .litertlm carry a vision encoder? (Gemma 4 E2B/E4B do; text-only conversions don't)
                val (fileVision, maxVis) = runCatching { ModelInfo.from(file.absolutePath).use { it.inputModalities().vision to runCatching { it.maxVisionTokenBudget() }.getOrDefault(0) } }
                    .onFailure { warn("couldn't read model info", it) }.getOrDefault(false to 0)
                maxVisionTokens = maxVis
                val base = buildList {
                    if (preferGpu && speculative) add("GPU" to true)
                    if (preferGpu) add("GPU" to false)
                    if (cpuSpeculative && speculative) add("CPU" to true)   // desktop test only
                    add("CPU" to false)
                }
                val tries = (if (fileVision) base.map { Triple(it.first, it.second, true) } else emptyList()) + base.map { Triple(it.first, it.second, false) }
                var last: Throwable? = null
                for ((be, spec, vis) in tries) {
                    progress("Starting ${file.nameWithoutExtension} on the $be${if (spec) " (speculative decoding)" else ""}${if (vis) " with vision" else ""}… first start can take a minute")
                    val cfg = EngineConfig(
                        modelPath = file.absolutePath,
                        backend = if (be == "GPU") Backend.GPU() else Backend.CPU(),
                        visionBackend = if (!vis) null else if (be == "GPU") Backend.GPU() else Backend.CPU(),
                        maxNumTokens = maxTokens,
                        maxNumImages = if (vis) MAX_IMAGES else null,
                        cacheDir = File(cacheDir, "litertlm").apply { mkdirs() }.absolutePath,
                        speculativeDecodingConfig = if (spec) SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE) else null,
                    )
                    val e = Engine(cfg)
                    try {
                        e.initialize()
                        // real generation self-test, so a GPU that only fails at decode time falls back now
                        progress("Testing the model on the $be…")
                        e.createConversation(ConversationConfig(maxOutputToken = 4)).use { it.sendMessage("Reply with OK.") }
                        engine = e; modelId = id; backend = be + if (spec) "+spec" else ""; hasVision = vis
                        return@runCatching backend!!
                    } catch (t: Throwable) {
                        warn("init on $be spec=$spec vision=$vis failed", t)
                        last = t; runCatching { e.close() }
                    }
                }
                throw IllegalStateException("Couldn't start the model: ${last?.message ?: last}")
            })
        }
    }

    fun chat(req: ChatReq, sink: Sink) {
        exec.execute {
            val e = engine
            if (e == null) { sink.error("No native model is running. Open Models and tap Run."); return@execute }
            cancelled = false
            try {
                var c = conv
                if (!req.reuse || c == null || !c.isAlive) {
                    runCatching { c?.close() }
                    c = e.createConversation(ConversationConfig(
                        systemInstruction = if (req.system.isNotBlank()) Contents.of(req.system) else null,
                        initialMessages = req.history.map {
                            when {
                                it.role != "user" -> Message.model(it.text)
                                it.images.isNotEmpty() && hasVision -> Message.user(Contents.of(it.images.map { b -> Content.ImageBytes(b) } + Content.Text(it.text)))
                                else -> Message.user(it.text)
                            }
                        },
                        samplerConfig = SamplerConfig(req.topK, req.topP, req.temperature, 0),
                        maxOutputToken = req.maxTokens.takeIf { it > 0 },
                        thinkingConfig = ThinkingConfig(req.think),
                    ))
                    conv = c
                }
                val conversation = c!!
                if (req.images.isNotEmpty() && !hasVision) throw IllegalStateException("This model can't see images (no vision encoder in the file).")
                if (req.images.isNotEmpty()) runCatching {   // never ask for more detail than the file supports
                    ExperimentalFlags.visualTokenBudget = req.visionTokens?.let { if (maxVisionTokens > 0) it.coerceAtMost(maxVisionTokens) else it }
                }
                val lock = Object()
                var finished = false
                var failed = false
                val t0 = System.nanoTime(); var chunks = 0
                val input = if (req.images.isEmpty()) Contents.of(req.user)
                            else Contents.of(req.images.take(MAX_IMAGES).map { Content.ImageBytes(it) } + Content.Text(req.user))
                conversation.sendMessageAsync(input, object : MessageCallback {
                    override fun onMessage(message: Message) {
                        message.channels["thought"]?.takeIf { it.isNotEmpty() }?.let { sink.delta("think", it) }
                        val text = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                        if (text.isNotEmpty()) { chunks++; sink.delta("raw", text) }
                    }
                    override fun onDone() { synchronized(lock) { finished = true; lock.notifyAll() } }
                    override fun onError(throwable: Throwable) {
                        synchronized(lock) { failed = !cancelled; finished = true; lock.notifyAll() }
                        if (failed) sink.error(throwable.message ?: throwable.toString())
                    }
                })
                synchronized(lock) { while (!finished) lock.wait(250) }
                if (failed) { runCatching { conversation.close() }; conv = null; return@execute }
                if (cancelled) {
                    // a cancelled turn leaves the conversation mid-answer: start fresh next time
                    runCatching { conversation.close() }; conv = null
                    sink.done(null, true); return@execute
                }
                val stats = runCatching {
                    val b = conversation.getBenchmarkInfo()
                    if (b.lastDecodeTokensPerSecond > 0) "${b.lastDecodeTokenCount} tokens · ${"%.1f".format(b.lastDecodeTokensPerSecond)} tok/s · $backend" else null
                }.getOrNull() ?: run {
                    val s = (System.nanoTime() - t0) / 1e9
                    "~${"%.1f".format(chunks / s.coerceAtLeast(0.1))} tok/s · $backend"
                }
                sink.done(stats, false)
            } catch (t: Throwable) {
                warn("chat failed", t)
                runCatching { conv?.close() }; conv = null
                if (cancelled) sink.done(null, true) else sink.error(t.message ?: t.toString())
            }
        }
    }

    /** Thread-safe: may be called from the UI thread while a reply is streaming. */
    fun cancel() { cancelled = true; runCatching { conv?.cancelProcess() } }

    fun resetConversation() { exec.execute { runCatching { conv?.close() }; conv = null } }

    fun unload(done: () -> Unit = {}) { cancel(); exec.execute { closeAll(); done() } }

    companion object { const val MAX_IMAGES = 4 }

    private fun closeAll() {
        runCatching { conv?.close() }; conv = null
        runCatching { engine?.close() }; engine = null
        modelId = null; backend = null; hasVision = false
    }

}
