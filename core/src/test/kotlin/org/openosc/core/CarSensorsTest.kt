package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.CarSensors
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CarSensorsTest {
    private val rnd = Random(12)

    /** [n] samples from [t0], quantised like an 8-bit ADC over [range] volts. */
    private fun capture(n: Int, dt: Double, t0: Double, noise: Double, range: Double, f: (Double) -> Double): FloatArray {
        val lsb = range / 256
        return FloatArray(n) { i -> (Math.round((f(t0 + i * dt) + noise * rnd.nextDouble(-1.0, 1.0)) / lsb) * lsb).toFloat() }
    }

    @Test
    fun goodInjector() {
        val dt = 2e-6
        val v = capture(10000, dt, -4e-3, 0.1, 80.0) { CarSensors.injectorSignal(it) }
        val r = CarSensors.injection(v, dt)
        assertNotNull(r)
        assertEquals(14.0, r.supply, 0.3)
        assertEquals(2.8e-3, r.pulseWidth, 0.05e-3)
        assertEquals(62.0, r.spike, 1.0)
        assertTrue(r.onVoltage < 0.8, r.toString())
        assertFalse(r.peakAndHold)
        assertNotNull(r.closing, r.toString())
        assertEquals(0.9e-3, r.closing!!, 0.1e-3)
        val c = CarSensors.injector(v, dt)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
    }

    @Test
    fun weakInjectorAndTwoPulses() {
        val dt = 4e-6
        val v = capture(10000, dt, -4e-3, 0.1, 80.0) { CarSensors.injectorSignal(it, period = 0.03, weak = true) }
        val r = CarSensors.injection(v, dt)
        assertNotNull(r)
        assertTrue(r.spike in 18.0..26.0, r.toString())
        assertEquals(0.03, r.period!!, 1e-4)
        val c = CarSensors.injector(v, dt)
        assertTrue(c.verdict == Verdict.WARN || c.verdict == Verdict.BAD, c.toString())
        assertTrue(c.summary.contains("shorted turns"), c.summary)
    }

    @Test
    fun noSupply() {
        val c = CarSensors.injector(FloatArray(1000) { 0.05f * rnd.nextFloat() }, 1e-6)
        assertEquals(Verdict.BAD, c.verdict)
        assertNull(CarSensors.injection(FloatArray(1000) { 14f }, 1e-6))
    }

    @Test
    fun goodAndLazyLambda() {
        val dt = 2e-3
        val good = capture(5000, dt, 0.37, 0.01, 1.6) { CarSensors.lambdaSignal(it) }
        val g = CarSensors.lambdaStats(good, dt)
        assertNotNull(g)
        assertEquals(1 / 1.1, g.rate, 0.1)
        assertTrue(g.rise!! < 0.06, g.toString())
        assertTrue(g.fall!! < 0.1, g.toString())
        assertEquals(Verdict.GOOD, CarSensors.lambda(good, dt).verdict, CarSensors.lambda(good, dt).toString())
        val lazy = capture(5000, dt, 0.37, 0.01, 1.6) { CarSensors.lambdaSignal(it, lazy = true) }
        val c = CarSensors.lambda(lazy, dt)
        assertTrue(c.verdict == Verdict.WARN || c.verdict == Verdict.BAD, c.toString())
        assertTrue(c.summary.contains("lazy") && c.summary.contains("0.8 V"), c.summary)
        // Stuck lean.
        val cold = CarSensors.lambda(capture(5000, dt, 0.0, 0.01, 1.6) { 0.12 }, dt)
        assertTrue(cold.summary.startsWith("Stuck lean"), cold.summary)
    }
}

class CarSensorsDemoTest {
    @Test
    fun theDemoInjector() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val session = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = org.openosc.core.analysis.Checks.setup(org.openosc.core.analysis.CheckKind.INJECTOR, null, org.openosc.core.analysis.LogicFamily.LVCMOS33)
            session.commands(listOf("DEMO:CAR INJECTOR"))
            engine.setChannelScale(1, s.voltsPerDiv)
            engine.setChannelOffset(1, s.offset!!)
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerSlope(s.triggerRising)
            engine.setTriggerLevel(s.triggerLevel)
            engine.setTriggerPosition(s.triggerPositionPercent)
            kotlinx.coroutines.delay(500)
            val seq = engine.frame.value?.seq ?: 0
            val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
            val t = f.trace(1)!!
            val c = CarSensors.injector(t.min, t.dt)
            assertEquals(Verdict.GOOD, c.verdict, "${t.count} at ${t.dt}: $c")
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}

class LambdaDemoTest {
    @Test
    fun theDemoLambdaRolls(): Unit = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val session = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = org.openosc.core.analysis.Checks.setup(org.openosc.core.analysis.CheckKind.LAMBDA, null, org.openosc.core.analysis.LogicFamily.LVCMOS33)
            session.commands(listOf("DEMO:CAR LAMBDA"))
            engine.setChannelScale(1, s.voltsPerDiv)
            engine.setChannelOffset(1, s.offset!!)
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerLevel(s.triggerLevel)
            var last: String = ""
            val ok = kotlinx.coroutines.withTimeoutOrNull(15000) {
                engine.frame.first { f ->
                    val t = f?.trace(1) ?: return@first false
                    val c = CarSensors.lambda(t.min, t.dt)
                    last = "${f.kind} ${t.count} at ${t.dt}: $c"
                    c.verdict == Verdict.GOOD
                }
            }
            assertNotNull(ok, last)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
