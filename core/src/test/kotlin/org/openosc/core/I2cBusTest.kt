package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.I2cBus
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class I2cBusTest {
    private val rnd = Random(21)

    private fun scl(rate: Double, pullUp: Double, dt: Double = 4e-9, n: Int = 20000): FloatArray {
        val t0 = rnd.nextDouble() * 1e-5
        return FloatArray(n) { i -> (I2cBus.clockSignal(t0 + i * dt, rate, pullUp) + 0.01 * rnd.nextDouble(-1.0, 1.0)).toFloat() }
    }

    @Test
    fun riseTimeAndCapacitance() {
        // 2.2 kΩ on 200 pF: tr = 0.8473 · 440 ns = 373 ns, fine for 100 kHz, too slow for 400 kHz.
        val r = I2cBus.analyze(scl(100e3, 2200.0), 4e-9, 3.3)
        assertNotNull(r)
        assertEquals(373e-9, r.rise!!, 15e-9)
        assertEquals(100e3, r.rate!!, 1e3)
        assertEquals(200e-12, I2cBus.capacitance(r.rise!!, 2200.0), 10e-12)
        val c = I2cBus.check(scl(100e3, 2200.0), 4e-9, 2200.0, 3.3)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.lines.any { it.label == "Fast enough for" && it.value == "Standard (100 kHz)" }, c.toString())
        // The range for Standard mode: (3.3 − 0.4) / 3 mA = 967 Ω up to 1 µs / (0.8473 · 200 pF) = 5.9 kΩ.
        val (lo, hi) = I2cBus.pullUpRange(I2cBus.Mode.STANDARD, 200e-12, 3.3)
        assertEquals(967.0, lo, 1.0)
        assertEquals(5901.0, hi, 10.0)
    }

    @Test
    fun weakPullUpAtFastMode() {
        val c = I2cBus.check(scl(400e3, 4700.0, dt = 2e-9), 2e-9, null, 3.3)
        assertEquals(Verdict.BAD, c.verdict, c.toString())
        assertTrue(c.summary.contains("slow rising edges") || c.summary.contains("does not reach"), c.summary)
    }

    @Test
    fun heldLow() {
        val c = I2cBus.check(FloatArray(1000) { 0.05f }, 1e-8, null, 3.3)
        assertEquals(Verdict.BAD, c.verdict)
    }
}

class I2cDemoTest {
    @Test
    fun theDemoBus(): Unit = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val session = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val fam = org.openosc.core.analysis.LogicFamily.LVCMOS33
            val s = org.openosc.core.analysis.Checks.setup(org.openosc.core.analysis.CheckKind.I2C, null, fam)
            engine.setChannelScale(1, s.voltsPerDiv)
            engine.setChannelOffset(1, -3 * s.voltsPerDiv)
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerLevel(s.triggerLevel)
            for ((r, verdict) in listOf(2200.0 to Verdict.GOOD, 10000.0 to Verdict.BAD)) {
                session.commands(listOf("DEMO:I2C ${r.toInt()}"))
                kotlinx.coroutines.delay(400)
                val seq = engine.frame.value?.seq ?: 0
                val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
                val t = f.trace(1)!!
                val c = I2cBus.check(t.min, t.dt, r, fam.supply)
                assertEquals(verdict, c.verdict, "$r ${t.count} at ${t.dt}: $c")
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
