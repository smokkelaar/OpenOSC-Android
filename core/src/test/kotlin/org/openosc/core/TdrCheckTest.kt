package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.TdrCheck
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TdrCheckTest {
    private val rnd = Random(4)

    private fun capture(lengthM: Double, end: TdrCheck.End, dt: Double, z0: Double = 50.0, n: Int = 400, noise: Double = 0.01): FloatArray {
        val t0 = -0.1 * n * dt + rnd.nextDouble() * dt
        return FloatArray(n) { i ->
            (TdrCheck.inputVoltage(t0 + i * dt, lengthM, 0.66, z0, 50.0, end, 3.3, 15e-9) + noise * rnd.nextDouble(-1.0, 1.0)).toFloat()
        }
    }

    @Test
    fun openCoaxAt20Ns() {
        val r = TdrCheck.analyze(capture(30.0, TdrCheck.End.OPEN, 20e-9), 20e-9, 0.66)
        assertNotNull(r)
        assertEquals(TdrCheck.End.OPEN, r.end)
        assertEquals(30.0, r.lengthM!!, 2.0)
        assertEquals(0.5, r.plateauShare!!, 0.03)
    }

    @Test
    fun shortAndFinerSampling() {
        val r = TdrCheck.analyze(capture(12.5, TdrCheck.End.SHORT, 2.5e-9, n = 2000), 2.5e-9, 0.66)
        assertNotNull(r)
        assertEquals(TdrCheck.End.SHORT, r.end)
        assertEquals(12.5, r.lengthM!!, 0.4)
    }

    @Test
    fun seventyFiveOhmCableAndTheVerdict() {
        val c = TdrCheck.check(capture(50.0, TdrCheck.End.OPEN, 10e-9, z0 = 75.0, n = 800), 10e-9, null)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.lines.any { it.label.startsWith("Cable impedance") && it.value.substringBefore(" Ω").toInt() in 68..82 }, c.toString())
        assertTrue(c.summary.contains("open end"), c.summary)
    }

    @Test
    fun averagingBeatsOneSample() {
        // 40 ns samples are 4 m of cable; the mean over frames at random phases lands much closer.
        val avg = TdrCheck.Averager()
        var c = TdrCheck.check(null, 0.0, null)
        repeat(48) { c = TdrCheck.check(capture(27.0, TdrCheck.End.OPEN, 40e-9, n = 200), 40e-9, 0.66, avg) }
        val len = c.lines.first { it.label == "Length" }.value.substringBefore(" m").toDouble()
        assertEquals(27.0, len, 0.6, c.toString())
        assertEquals(48, avg.count)
        // Another cable starts the mean over.
        TdrCheck.check(capture(60.0, TdrCheck.End.OPEN, 40e-9, n = 200), 40e-9, 0.66, avg)
        assertEquals(1, avg.count)
    }

    @Test
    fun matchedEndShowsNoReflection() {
        val r = TdrCheck.analyze(capture(30.0, TdrCheck.End.MATCHED, 20e-9), 20e-9, 0.66)
        assertNotNull(r)
        assertEquals(TdrCheck.End.MATCHED, r.end)
        assertNull(r.lengthM)
    }
}

class TdrDemoTest {
    @Test
    fun theDemoCable() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val session = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            session.commands(listOf("DEMO:PART CABLE", "SOUR:FUNC SQU", "SOUR:FREQ 100000", "OUTP ON"))
            engine.setChannelScale(1, 0.5)
            engine.setChannelOffset(1, -1.5)
            engine.setTimeScale(200e-9)
            engine.setTriggerLevel(0.8)
            engine.setTriggerPosition(10.0)
            kotlinx.coroutines.delay(600)
            val seq = engine.frame.value?.seq ?: 0
            val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
            val t = f.trace(1)!!
            val c = TdrCheck.check(t.min, t.dt, 0.66)
            assertTrue(c.lines.any { it.label == "Length" && it.value.substringBefore(" m").toDouble() in 28.5..31.5 }, "${t.count} at ${t.dt}: $c")
            assertTrue(c.summary.contains("open end"), c.summary)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
