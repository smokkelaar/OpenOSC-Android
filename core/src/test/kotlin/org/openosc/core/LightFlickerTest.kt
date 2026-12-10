package org.openosc.core

import org.openosc.core.analysis.LightFlicker
import org.openosc.core.analysis.Verdict
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LightFlickerTest {
    private val rnd = Random(9)

    private fun capture(n: Int, dt: Double, noise: Double = 0.003, f: (Double) -> Double): FloatArray {
        val t0 = rnd.nextDouble()
        return FloatArray(n) { i -> (f(t0 + i * dt) + noise * rnd.nextDouble(-1.0, 1.0)).toFloat() }
    }

    @Test
    fun thresholdAndLimits() {
        // The visibility threshold is lowest near 100 Hz and reaches 1 by 2 kHz.
        assertEquals(0.256, LightFlicker.threshold(100.0), 0.01)
        assertEquals(1.0, LightFlicker.threshold(2000.0), 0.01)
        val (none, low) = LightFlicker.ieeeLimits(100.0)
        assertEquals(3.33, none, 0.01)
        assertEquals(8.0, low, 0.01)
        assertEquals(LightFlicker.Risk.LOW, LightFlicker.risk(100.0, 0.05))
    }

    @Test
    fun sineModulationGivesKnownValues() {
        // 10 % sinusoidal modulation at 100 Hz: SVM = 0.1 / T(100), flicker index 0.1 / π.
        val r = LightFlicker.analyze(capture(3000, 20e-6, 0.0) { 1.0 + 0.1 * sin(2 * PI * 100 * it) }, 20e-6)
        assertNotNull(r)
        assertEquals(100.0, r.frequency!!, 1.0)
        assertEquals(0.1, r.modulation, 0.005)
        assertEquals(0.1 / PI, r.flickerIndex!!, 0.003)
        assertEquals(0.1 / LightFlicker.threshold(100.0), r.svm!!, 0.03)
        assertEquals(LightFlicker.Risk.HIGH, r.risk)
    }

    @Test
    fun theThreeLamps() {
        val dt = 10e-6
        val steady = LightFlicker.check(capture(10000, dt) { LightFlicker.lamp("STEADY", it) }, dt, null)
        assertEquals(Verdict.GOOD, steady.verdict, steady.toString())
        val cheap = LightFlicker.check(capture(10000, dt) { LightFlicker.lamp("CHEAP", it) }, dt, null)
        assertEquals(Verdict.BAD, cheap.verdict, cheap.toString())
        assertTrue(cheap.lines.any { it.value.contains("twice the 50") }, cheap.toString())
        val pwm = LightFlicker.analyze(capture(10000, dt) { LightFlicker.lamp("PWM", it) }, dt)
        assertNotNull(pwm)
        assertEquals(1000.0, pwm.frequency!!, 10.0)
        assertEquals(1.0, pwm.modulation, 0.01)
        assertEquals(LightFlicker.Risk.HIGH, pwm.risk)
        // 1.77 from the fundamental and 1.01 from the second harmonic.
        assertEquals(1.85, pwm.svm!!, 0.1, pwm.toString())
        // PWM at 4 kHz is past what the eye follows: no SVM components, no IEEE effect.
        val fast = LightFlicker.analyze(capture(10000, 2e-6) { if ((it * 4000) % 1.0 < 0.3) 1.2 else 0.0 }, 2e-6)
        assertNotNull(fast)
        assertEquals(LightFlicker.Risk.NONE, fast.risk)
        assertNull(fast.svm)
    }

    @Test
    fun darkAndSteady() {
        assertNull(LightFlicker.analyze(capture(1000, 1e-4, 0.002) { 0.0 }, 1e-4))
        // A dark level subtracts: 0.3 V of offset on 10 % flicker.
        val r = LightFlicker.analyze(capture(4000, 20e-6, 0.0) { 0.3 + 1.0 + 0.1 * sin(2 * PI * 120 * it) }, 20e-6, 0.3)
        assertNotNull(r)
        assertEquals(0.1, r.modulation, 0.005)
        assertEquals(120.0, r.frequency!!, 1.5)
    }
}

class LightDemoTest {
    @Test
    fun theDemoLamps() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val session = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = org.openosc.core.analysis.Checks.setup(org.openosc.core.analysis.CheckKind.LIGHT, null, org.openosc.core.analysis.LogicFamily.LVCMOS33)
            engine.setChannelScale(1, s.voltsPerDiv)
            engine.setChannelOffset(1, s.offset!!)
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerLevel(s.triggerLevel)
            for ((lamp, verdict) in listOf("CHEAP" to Verdict.BAD, "STEADY" to Verdict.GOOD, "PWM" to Verdict.BAD)) {
                session.commands(listOf("DEMO:LIGHT $lamp"))
                kotlinx.coroutines.delay(400)
                val seq = engine.frame.value?.seq ?: 0
                val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
                val t = f.trace(1)!!
                val c = LightFlicker.check(t.min, t.dt, null)
                assertEquals(verdict, c.verdict, "$lamp ${t.count} at ${t.dt}: $c")
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
