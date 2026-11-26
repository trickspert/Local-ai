package app.nebula.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadPlanTest {
    @Test fun textPathMatchesWorkingDefault() {
        // speculative off by default → plain GPU first, CPU as the fallback (the 1.2.x path)
        assertEquals(listOf("GPU", "GPU+spec", "CPU"), LoadPlan.text(preferGpu = true, speculative = false).map { it.label() })
        assertEquals(listOf("GPU+spec", "GPU", "CPU"), LoadPlan.text(true, true).map { it.label() })
        assertEquals(listOf("CPU"), LoadPlan.text(false, true).map { it.label() })
        assertTrue(LoadPlan.text(true, true).all { it.vision == null })   // normal loads never start the vision encoder
        // plain GPU crashed once → next launch goes straight to the setup known to run on the phone
        val bad = setOf(LoadPlan.Attempt("GPU", false, null).key("e4b"))
        assertEquals(listOf("GPU+spec", "CPU"), LoadPlan.plan("e4b", LoadPlan.text(true, false)) { it in bad }.map { it.label() })
    }

    @Test fun visionTriesGpuThenCpuEncoder() {
        assertEquals(listOf("GPU + vision on GPU", "GPU + vision on CPU", "CPU + vision on CPU"), LoadPlan.vision(true).map { it.label() })
        assertEquals(listOf("CPU + vision on CPU"), LoadPlan.vision(false).map { it.label() })
    }

    @Test fun crashedStepIsSkippedNextTime() {
        val bad = setOf(LoadPlan.Attempt("GPU", false, "GPU").key("gemma4-e4b-abl"))
        val left = LoadPlan.plan("gemma4-e4b-abl", LoadPlan.vision(true)) { it in bad }
        assertEquals(listOf("GPU + vision on CPU", "CPU + vision on CPU"), left.map { it.label() })
        // a crash with one model doesn't affect another
        assertEquals(3, LoadPlan.plan("gemma4-e2b", LoadPlan.vision(true)) { it in bad }.size)
    }

    @Test fun keysAreStableAndDistinct() {
        val keys = (LoadPlan.text(true, true) + LoadPlan.vision(true)).map { it.key("m") }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals("m|GPU|spec=false|vision=off", LoadPlan.Attempt("GPU", false, null).key("m"))
    }
}
