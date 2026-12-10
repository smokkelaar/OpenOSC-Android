package org.openosc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openosc.core.demo.DemoInstrument
import org.openosc.core.model.FrameKind
import org.openosc.core.scope.EngineState
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scpi.ScpiSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngineDemoTest {
    @Test
    fun sessionTalksToDemo() = runBlocking {
        val s = ScpiSession(DemoInstrument())
        assertTrue(s.query("*IDN?")!!.startsWith("OpenOSC"))
        s.commands(listOf("WAV:STAR 1", "WAV:STOP 100", "WAV:POIN 0"))
        val block = s.queryBlock("WAV:FRAM?", 2000, before = listOf("WAV:SNAP"))
        assertNotNull(block)
        val f = org.openosc.core.proto.Parsers.parseFrameBlock(block)
        assertNotNull(f)
        assertEquals(100, f.trace(1)!!.count)
        assertEquals("NAN", s.query("FOO:BAR?"))
        assertEquals(listOf("-113,\"Undefined header\""), s.readErrors())
    }

    @Test
    fun engineStreamsFramesAndFollowsControls() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val demo = DemoInstrument()
        val engine = ScopeEngine(ScpiSession(demo), scope)
        try {
            engine.start()
            val f = withTimeout(5000) { engine.frame.first { it != null && it.kind == FrameKind.WAVE } }!!
            assertEquals(EngineState.Running, engine.state.value)
            val t1 = f.trace(1)!!
            val t2 = f.trace(2)!!
            // CH1: 1 V sine with a little distortion; CH2: 0..3.3 V pulses.
            assertTrue(t1.min.maxOrNull()!! in 0.8f..1.3f, "ch1 max ${t1.min.maxOrNull()}")
            assertTrue(t1.min.minOrNull()!! in -1.3f..-0.8f)
            assertTrue(t2.min.maxOrNull()!! in 3.0f..3.6f)
            // The trigger (t = 0) is inside the fetched window.
            assertTrue(t1.t0 < 0.0 && t1.tEnd > 0.0)
            val settings = engine.settings.value!!
            assertEquals(500e-6, settings.timeScale, 1e-12)

            engine.stepTimeScale(+1)
            withTimeout(5000) { engine.settings.first { it != null && it.timeScale == 1e-3 } }
            // A fresh window for the new time base: it spans at least the 10 ms screen.
            withTimeout(5000) {
                while (true) {
                    val fr = engine.frame.value
                    if (fr != null && fr.trace(1)!!.let { it.tEnd - it.t0 } >= 9.9e-3) break
                    delay(20)
                }
            }

            engine.stopAcquisition()
            val rec = withTimeout(5000) { engine.record.first { it != null } }!!
            assertEquals(16384, rec.trace(1)!!.count)
            assertTrue(engine.status.value!!.stopped)

            engine.run()
            withTimeout(5000) { engine.status.first { it != null && !it.stopped } }
            assertTrue(engine.stats.value.skipped < 5)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
