package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.CoilSaturation
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoilSaturationTest {
    private val rnd = Random(6)
    private val n = 8192
    private val t0 = -5e-6
    private val dt = 50e-6 / n

    /** 8-bit steps of 0.2 V/div. */
    private fun capture(f: (Double) -> Double): FloatArray {
        val lsb = 0.2 * 3 / 80
        return FloatArray(n) { i -> (Math.round((f(t0 + i * dt) + 0.003 * rnd.nextDouble(-1.0, 1.0)) / lsb) * lsb).toFloat() }
    }

    @Test
    fun aCoilThatHolds() {
        val r = assertNotNull(CoilSaturation.analyze(capture { CoilSaturation.demoShunt("GOOD", it) }, dt, 0.1, 12.0))
        assertEquals(100e-6, r.inductance!!, 5e-6)
        // From 5 % of the peak (1.5 µs in) to the end of the 30 µs pulse.
        assertEquals(28.5e-6, r.width, 1e-6)
        assertNull(r.i20, "${r.i20}")
        val c = CoilSaturation.check(capture { CoilSaturation.demoShunt("GOOD", it) }, dt, 0.1, 12.0)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("No saturation"), c.summary)
    }

    @Test
    fun aCoilThatSaturates() {
        val r = assertNotNull(CoilSaturation.analyze(capture { CoilSaturation.demoShunt("SAT", it) }, dt, 0.1, 12.0))
        // L(i) = L0 / (1 + (i/2.5)^4): down 20 % at 1.77 A, halved at 2.5 A.
        assertEquals(1.77, r.i20!!, 0.25)
        assertEquals(2.5, r.i50!!, 0.3)
        assertEquals(100e-6, r.inductance!!, 8e-6)
        val c = CoilSaturation.check(capture { CoilSaturation.demoShunt("SAT", it) }, dt, 0.1, 12.0)
        assertEquals(Verdict.BAD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Saturates"), c.summary)
    }

    @Test
    fun inputs() {
        assertEquals(0.1 to 12.0, CoilSaturation.parse("0.1/12"))
        assertEquals(0.05 to null, CoilSaturation.parse("50m"))
        assertEquals(null to null, CoilSaturation.parse(""))
        assertEquals(Verdict.INFO, CoilSaturation.check(capture { 0.0 }, dt, 0.1, 12.0).verdict)
        assertTrue(CoilSaturation.check(capture { 0.0 }, dt, null, null).summary.startsWith("Enter the shunt"))
        val r = CoilSaturation.check(capture { CoilSaturation.demoShunt("GOOD", it) }, dt, 0.1, null)
        assertTrue(r.lines.any { it.value == "enter the supply voltage" }, r.toString())
    }
}

class CoilDemoTest {
    @Test
    fun theDemoCoils() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = Checks.setup(CheckKind.COIL, null, LogicFamily.LVCMOS33)
            engine.setChannelScale(1, s.voltsPerDiv)
            engine.setChannelOffset(1, -3 * s.voltsPerDiv)
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerSource(1)
            engine.setTriggerLevel(s.triggerLevel)
            engine.setTriggerPosition(s.triggerPositionPercent)
            for ((mode, verdict) in listOf("GOOD" to Verdict.GOOD, "SAT" to Verdict.BAD)) {
                engine.command("DEMO:COIL $mode")
                kotlinx.coroutines.delay(400)
                val seq = engine.frame.value?.seq ?: 0
                val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
                val t = f.trace(1)!!
                val c = CoilSaturation.check(t.min, t.dt, 0.1, 12.0)
                assertEquals(verdict, c.verdict, "$mode ${t.count} at ${t.dt} from ${t.t0}: $c")
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
