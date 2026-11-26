package app.nebula.ai

/**
 * Which engine setups to try, in order, and how to skip ones that crashed the app before.
 * A native crash (GPU driver fault, out-of-memory kill) can't be caught, so before each risky
 * step its [Attempt.key] is written down; if the app dies mid-step, the next launch marks that
 * key bad and [plan] leaves it out. Pure logic, unit-tested on the desktop.
 */
object LoadPlan {
    data class Attempt(val backend: String, val spec: Boolean, val vision: String?) {
        fun key(id: String) = "$id|$backend|spec=$spec|vision=${vision ?: "off"}"
        fun label() = backend + (if (spec) "+spec" else "") + (vision?.let { " + vision on $it" } ?: "")
    }

    /**
     * Text-only setups. With speculative decoding off (the default, exact numbers) plain GPU goes first; if that
     * ever crashes on a phone, GPU+spec is next: it's the setup that ran at ~40 tok/s on a Galaxy S25 Ultra
     * (numbers can be garbled there, and the UI says so). CPU is always last.
     */
    fun text(preferGpu: Boolean, speculative: Boolean, cpuSpeculative: Boolean = false): List<Attempt> = buildList {
        if (preferGpu) {
            if (speculative) { add(Attempt("GPU", true, null)); add(Attempt("GPU", false, null)) }
            else { add(Attempt("GPU", false, null)); add(Attempt("GPU", true, null)) }
        }
        if (cpuSpeculative && speculative) add(Attempt("CPU", true, null))
        add(Attempt("CPU", false, null))
    }

    /** Vision setups, safest-to-fastest reversed: GPU encoder first, then CPU encoder (less GPU memory). */
    fun vision(preferGpu: Boolean): List<Attempt> = buildList {
        if (preferGpu) { add(Attempt("GPU", false, "GPU")); add(Attempt("GPU", false, "CPU")) }
        add(Attempt("CPU", false, "CPU"))
    }

    fun plan(id: String, attempts: List<Attempt>, isBad: (String) -> Boolean): List<Attempt> =
        attempts.filterNot { isBad(it.key(id)) }

    const val INFO_STAGE = "info"   // reading the model header (ModelInfo) is guarded too
}
