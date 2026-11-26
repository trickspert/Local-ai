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
    private val trail: (event: String, model: String?, backend: String?, detail: String) -> Unit = { _, _, _, _ -> },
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

    /** Remembers which native step is running so a crash in it can be skipped next launch (see [LoadPlan]). */
    interface Guard {
        fun isBad(key: String): Boolean
        fun begin(key: String)
        fun end()
    }
    object NoGuard : Guard { override fun isBad(key: String) = false; override fun begin(key: String) {}; override fun end() {} }

    @Volatile var visionError: String? = null; private set
    /** Chat template override (Jinja) for model files whose built-in template the runtime can't run. */
    @Volatile var chatTemplate: String? = null; private set

    /**
     * Loads [file] text-only by default (the path that works on every phone). With [wantVision] it adds Gemma's
     * vision encoder, GPU first then CPU; if vision can't start, the model is loaded text-only again and
     * [visionError] says why. Every native step is wrapped in [guard] so a hard crash is never repeated.
     */
    fun load(id: String, file: File, maxTokens: Int, preferGpu: Boolean, speculative: Boolean,
             progress: (String) -> Unit, result: (Result<String>) -> Unit, cpuSpeculative: Boolean = false,
             wantVision: Boolean = false, guard: Guard = NoGuard, template: String? = null) {
        exec.execute {
            result(runCatching {
                closeAll(); visionError = null; chatTemplate = TEMPLATES[template]
                require(file.exists() && file.length() > 0) { "model file is missing; download it again" }
                runCatching { ExperimentalFlags.enableBenchmark = true }
                if (wantVision) {
                    // read the vision token budget from the file header; guarded because it's a native call
                    val infoKey = "$id|${LoadPlan.INFO_STAGE}"
                    if (!guard.isBad(infoKey)) {
                        guard.begin(infoKey)
                        try { maxVisionTokens = ModelInfo.from(file.absolutePath).use { runCatching { it.maxVisionTokenBudget() }.getOrDefault(0) } }
                        catch (t: Throwable) { warn("couldn't read model info", t) }
                        finally { guard.end() }
                    }
                    if (maxVisionTokens <= 0) maxVisionTokens = 280   // Gemma 4 E2B/E4B value, measured
                    val vis = LoadPlan.plan(id, LoadPlan.vision(preferGpu), guard::isBad)
                    val r = tryAll(id, file, maxTokens, vis, progress, guard)
                    if (r != null) return@runCatching r
                    visionError = if (vis.isEmpty()) "Vision crashed this phone before, so it stays off for this model (Settings → Diagnostics → Reset safe mode to retry)."
                                  else "Vision couldn't start on this phone: ${lastError?.message ?: "unknown error"}"
                    progress("Vision unavailable, starting text-only…")
                }
                val txt = LoadPlan.plan(id, LoadPlan.text(preferGpu, speculative, cpuSpeculative), guard::isBad)
                if (txt.isEmpty()) throw IllegalStateException("Every way of starting this model crashed the app before. Open Settings → Diagnostics, send the report, then tap Reset safe mode to try again.")
                tryAll(id, file, maxTokens, txt, progress, guard)
                    ?: throw IllegalStateException("Couldn't start the model: ${lastError?.message ?: lastError}")
            })
        }
    }

    @Volatile private var lastError: Throwable? = null

    private fun tryAll(id: String, file: File, maxTokens: Int, attempts: List<LoadPlan.Attempt>, progress: (String) -> Unit, guard: Guard): String? {
        for (at in attempts) {
            progress("Starting ${file.nameWithoutExtension} on the ${at.label()}… first start can take a minute")
            val cfg = EngineConfig(
                modelPath = file.absolutePath,
                backend = if (at.backend == "GPU") Backend.GPU() else Backend.CPU(),
                visionBackend = when (at.vision) { "GPU" -> Backend.GPU(); "CPU" -> Backend.CPU(); else -> null },
                maxNumTokens = maxTokens,
                maxNumImages = if (at.vision != null) MAX_IMAGES else null,
                cacheDir = File(cacheDir, "litertlm").apply { mkdirs() }.absolutePath,
                speculativeDecodingConfig = if (at.spec) SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE) else null,
            )
            trail("load.try", id, at.label(), "ctx=$maxTokens")
            guard.begin(at.key(id))
            val e = try { Engine(cfg) } catch (t: Throwable) { guard.end(); lastError = t; continue }
            try {
                e.initialize()
                // real generation self-test, so a GPU that only fails at decode time falls back now
                progress("Testing the model on the ${at.label()}…")
                e.createConversation(ConversationConfig(maxOutputToken = 4, chatTemplate = chatTemplate)).use { it.sendMessage("Reply with OK.") }
                guard.end()
                engine = e; modelId = id; backend = at.backend + if (at.spec) "+spec" else ""; hasVision = at.vision != null
                trail("load.ok", id, at.label(), "ctx=$maxTokens")
                return backend
            } catch (t: Throwable) {
                guard.end()
                warn("init ${at.key(id)} failed", t)
                trail("load.fail", id, at.label(), t.message ?: t.toString())
                lastError = t; runCatching { e.close() }
            }
        }
        return null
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
                        chatTemplate = chatTemplate,
                    ))
                    conv = c
                }
                val conversation = c!!
                if (req.images.isNotEmpty() && !hasVision) throw IllegalStateException("This model can't see images (no vision encoder in the file).")
                // only touch the experimental budget flag to go *below* the file's default; never above it
                val budget = req.visionTokens?.takeIf { it > 0 && maxVisionTokens > 0 && it < maxVisionTokens }
                runCatching { ExperimentalFlags.visualTokenBudget = budget }
                val lock = Object()
                var finished = false
                var failed = false
                val t0 = System.nanoTime(); var chunks = 0
                trail("chat.start", modelId, backend, "images=${req.images.size} history=${req.history.size} reuse=${req.reuse} chars=${req.user.length}")
                var first = true
                val input = if (req.images.isEmpty()) Contents.of(req.user)
                            else Contents.of(req.images.take(MAX_IMAGES).map { Content.ImageBytes(it) } + Content.Text(req.user))
                conversation.sendMessageAsync(input, object : MessageCallback {
                    override fun onMessage(message: Message) {
                        if (first) { first = false; trail("chat.first", modelId, backend, "") }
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
                trail("chat.done", modelId, backend, stats ?: "")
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

    fun unload(done: () -> Unit = {}) { cancel(); exec.execute { closeAll(); trail("unload", null, null, ""); done() } }

    companion object {
        const val MAX_IMAGES = 4
        /** ChatML (Qwen), written with only the Jinja features the runtime supports; content may be a string or a list of parts. */
        private const val CHATML = """{%- for message in messages -%}
{{- '<|im_start|>' ~ message.role ~ '\n' -}}
{%- if message.content is string -%}{{- message.content -}}
{%- else -%}{%- for part in message.content -%}{%- if part.type == 'text' -%}{{- part.text -}}{%- endif -%}{%- endfor -%}{%- endif -%}
{{- '<|im_end|>\n' -}}
{%- endfor -%}
{%- if add_generation_prompt -%}{{- '<|im_start|>assistant\n' -}}{%- endif -%}"""
        val TEMPLATES = mapOf("chatml" to CHATML)
    }

    private fun closeAll() {
        runCatching { conv?.close() }; conv = null
        runCatching { engine?.close() }; engine = null
        modelId = null; backend = null; hasVision = false
    }

}
