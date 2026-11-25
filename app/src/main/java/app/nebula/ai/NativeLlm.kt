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
    data class Turn(val role: String, val text: String)
    data class ChatReq(
        val system: String, val history: List<Turn>, val user: String, val think: Boolean,
        val temperature: Double, val topP: Double, val topK: Int, val maxTokens: Int, val reuse: Boolean,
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
    @Volatile private var cancelled = false

    /** Loads [file]; tries GPU (+speculative decoding) → GPU → CPU. Returns the backend that worked. */
    fun load(id: String, file: File, maxTokens: Int, preferGpu: Boolean, speculative: Boolean,
             progress: (String) -> Unit, result: (Result<String>) -> Unit, cpuSpeculative: Boolean = false) {
        exec.execute {
            result(runCatching {
                closeAll()
                require(file.exists() && file.length() > 0) { "model file is missing; download it again" }
                runCatching { ExperimentalFlags.enableBenchmark = true }
                val tries = buildList {
                    if (preferGpu && speculative) add("GPU" to true)
                    if (preferGpu) add("GPU" to false)
                    if (cpuSpeculative && speculative) add("CPU" to true)   // desktop test only
                    add("CPU" to false)
                }
                var last: Throwable? = null
                for ((be, spec) in tries) {
                    progress("Starting ${file.nameWithoutExtension} on the $be${if (spec) " (speculative decoding)" else ""}… first start can take a minute")
                    val cfg = EngineConfig(
                        modelPath = file.absolutePath,
                        backend = if (be == "GPU") Backend.GPU() else Backend.CPU(),
                        maxNumTokens = maxTokens,
                        cacheDir = File(cacheDir, "litertlm").apply { mkdirs() }.absolutePath,
                        speculativeDecodingConfig = if (spec) SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE) else null,
                    )
                    val e = Engine(cfg)
                    try {
                        e.initialize()
                        // real generation self-test, so a GPU that only fails at decode time falls back now
                        progress("Testing the model on the $be…")
                        e.createConversation(ConversationConfig(maxOutputToken = 4)).use { it.sendMessage("Reply with OK.") }
                        engine = e; modelId = id; backend = be + if (spec) "+spec" else ""
                        return@runCatching backend!!
                    } catch (t: Throwable) {
                        warn("init on $be spec=$spec failed", t)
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
                        initialMessages = req.history.map { if (it.role == "user") Message.user(it.text) else Message.model(it.text) },
                        samplerConfig = SamplerConfig(req.topK, req.topP, req.temperature, 0),
                        maxOutputToken = req.maxTokens.takeIf { it > 0 },
                        thinkingConfig = ThinkingConfig(req.think),
                    ))
                    conv = c
                }
                val conversation = c!!
                val lock = Object()
                var finished = false
                var failed = false
                val t0 = System.nanoTime(); var chunks = 0
                conversation.sendMessageAsync(req.user, object : MessageCallback {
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

    private fun closeAll() {
        runCatching { conv?.close() }; conv = null
        runCatching { engine?.close() }; engine = null
        modelId = null; backend = null
    }

}
