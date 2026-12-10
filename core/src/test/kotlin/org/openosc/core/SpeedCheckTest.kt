package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.SpeedCheck
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SpeedCheckTest {
    private val rnd = Random(9)

    private fun wheel(rpm: Double, slots: Int, missing: Int, seconds: Double, dt: Double): FloatArray =
        FloatArray((seconds / dt).toInt()) { (SpeedCheck.wheelSignal(it * dt + 0.013, rpm, slots, missing, 3.0) + 0.05 * rnd.nextDouble(-1.0, 1.0)).toFloat() }

    @Test
    fun recognisesA60Minus2WheelAtIdle() {
        val r = SpeedCheck.analyze(wheel(820.0, 60, 2, 0.24, 5e-6), 5e-6, null)
        assertNotNull(r)
        assertEquals(SpeedCheck.Wheel(60, 2), r.wheel)
        assertEquals(820.0, r.rpm!!, 4.0)
        assertTrue(r.jitter < 0.02, "jitter ${r.jitter}")
    }

    @Test
    fun recognisesA36Minus1Wheel() {
        val c = SpeedCheck.check(wheel(2500.0, 36, 1, 0.1, 2e-6), 2e-6, null)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.summary.contains("36−1") && c.summary.contains("2500 rpm"), c.summary)
    }

    @Test
    fun hallSensorWithPulsesPerRevolution() {
        // A fan's tach: 2 pulses per revolution at 1800 rpm = 60 Hz.
        val dt = 1e-5
        val v = FloatArray(20000) { i -> if (((i * dt) * 60.0) % 1.0 < 0.5) 0.1f else 4.9f }
        val c = SpeedCheck.check(v, dt, 2)
        assertTrue(c.lines.any { it.label == "Speed" && it.value == "1800 rpm" }, c.toString())
        assertTrue(SpeedCheck.check(v, dt, null).summary.startsWith("Enter the pulses"))
    }
}

class SpeedDemoTest {
    @Test
    fun theDemoCrankSensor() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            engine.command("DEMO:CAR WHEEL")
            engine.setCoupling(1, true)
            engine.setChannelScale(1, 2.0)
            engine.setChannelOffset(1, 0.0)
            engine.setTimeScale(20e-3)
            kotlinx.coroutines.delay(600)
            val seq = engine.frame.value?.seq ?: 0
            val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
            val t = f.trace(1)!!
            val c = SpeedCheck.check(t.min, t.dt, null)
            assertTrue(c.summary.contains("60−2") && c.lines.any { it.label == "Speed" && it.value.removeSuffix(" rpm").toInt() in 840..860 }, "${t.count} at ${t.dt}: $c")
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
