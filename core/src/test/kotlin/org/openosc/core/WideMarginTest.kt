package org.openosc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openosc.core.demo.DemoInstrument
import org.openosc.core.model.FrameKind
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scpi.ScpiSession
import kotlin.test.Test
import kotlin.test.assertTrue

class WideMarginTest {
    @Test
    fun `a filtered channel gets a quarter of the screen extra on both sides`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val engine = ScopeEngine(ScpiSession(DemoInstrument()), scope)
            engine.pointsCap = 1024 // Less than the samples on the screen, where the margin was 16 samples.
            engine.start()
            withTimeout(10_000) { engine.frame.first { it?.kind == FrameKind.WAVE } }
            val screen = 10 * engine.settings.value!!.timeScale
            fun span(f: org.openosc.core.model.Frame) = f.traces[0].let { it.tEnd - it.t0 }
            withTimeout(10_000) { engine.frame.first { it != null && it.kind == FrameKind.WAVE && span(it) < 1.1 * screen } }
            engine.wideMargin = true
            val f = withTimeout(10_000) { engine.frame.first { it != null && it.kind == FrameKind.WAVE && span(it) > 1.4 * screen } }!!
            assertTrue(f.traces[0].t0 < -0.7 * screen && f.traces[0].tEnd > 0.7 * screen, "${f.traces[0].t0}..${f.traces[0].tEnd} for $screen")
        } finally {
            scope.cancel()
        }
    }
}
