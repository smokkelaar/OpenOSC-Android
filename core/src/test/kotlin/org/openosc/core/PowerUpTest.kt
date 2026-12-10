package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.PowerUp
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PowerUpTest {
    private val rnd = Random(3)
    private val n = 4000
    private val t0 = -1e-3
    private val dt = 10e-3 / n

    /** A capture with 8-bit steps at 1 V/div and a little noise. */
    private fun capture(f: (Double) -> Double): FloatArray {
        val lsb = 3.0 / 80
        return FloatArray(n) { i ->
            val v = f(t0 + i * dt) + 0.01 * rnd.nextDouble(-1.0, 1.0)
            (Math.round(v / lsb) * lsb).toFloat()
        }
    }

    @Test
    fun aCleanStart() {
        val a = capture { PowerUp.demoRail("GOOD", 1, it) }
        val b = capture { PowerUp.demoRail("GOOD", 2, it) }
        val r1 = assertNotNull(PowerUp.rail(a, t0, dt))
        assertEquals(3.3, r1.final, 0.04)
        assertEquals(0.0, r1.start, 0.04)
        // Smoothstep: 10 % at 0.196, 90 % at 0.804 of the 1 ms ramp.
        assertEquals(0.61e-3, r1.riseTime, 0.03e-3)
        assertTrue(r1.monotonic)
        assertTrue(r1.overshootPct < 3, "${r1.overshootPct}")
        val r2 = assertNotNull(PowerUp.rail(b, t0, dt))
        assertEquals(2.6e-3 + 0.098e-3, r2.t10, 0.02e-3)
        val c = PowerUp.check(a, b, t0, dt, listOf(3.3, 1.8))
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Clean start"), c.summary)
        assertTrue(c.lines.any { it.label == "Order" && it.value.startsWith("CH1 first") }, c.toString())
        assertTrue(c.lines.any { it.label == "CH2 starts" && it.value.contains("after CH1 is up") }, c.toString())
    }

    @Test
    fun aDipWhileRising() {
        val a = capture { PowerUp.demoRail("DIP", 1, it) }
        val r = assertNotNull(PowerUp.rail(a, t0, dt))
        assertFalse(r.monotonic)
        assertTrue(r.dip in 0.3..0.65, "${r.dip}")
        assertEquals(2.0, r.dipLevel!!, 0.3)
        val c = PowerUp.check(a, null, t0, dt)
        assertEquals(Verdict.BAD, c.verdict)
        assertTrue(c.summary.contains("falls back"), c.summary)
    }

    @Test
    fun aRingingRegulator() {
        val a = capture { PowerUp.demoRail("OVER", 1, it) }
        val b = capture { PowerUp.demoRail("OVER", 2, it) }
        val r2 = assertNotNull(PowerUp.rail(b, t0, dt))
        assertEquals(25.0, r2.overshootPct, 4.0)
        assertTrue(r2.monotonic, "ringing after the rise is not a dip")
        val c = PowerUp.check(a, b, t0, dt, listOf(3.3, 1.8))
        assertEquals(Verdict.BAD, c.verdict)
        assertTrue(c.summary.contains("CH2 overshoots"), c.summary)
    }

    @Test
    fun aRailThatHadNotDischarged() {
        val a = capture { 1.0 + 2.3 * PowerUp.demoRail("GOOD", 1, it) / 3.3 }
        val c = PowerUp.check(a, null, t0, dt, listOf(3.3))
        assertEquals(Verdict.WARN, c.verdict, c.toString())
        assertTrue(c.lines.any { it.label == "CH1 started from" }, c.toString())
    }

    @Test
    fun wrongLevelAndNoRise() {
        val a = capture { 3.0 / 3.3 * PowerUp.demoRail("GOOD", 1, it) }
        val c = PowerUp.check(a, null, t0, dt, listOf(3.3))
        assertEquals(Verdict.WARN, c.verdict, c.toString())
        assertNull(PowerUp.rail(capture { 3.3 }, t0, dt))
        assertEquals(Verdict.WARN, PowerUp.check(capture { 0.0 }, capture { 1.8 }, t0, dt).verdict)
        // A rail that is still climbing at the end of the record.
        val slow = capture { (it / 20e-3).coerceIn(0.0, 1.0) * 5 }
        val r = PowerUp.check(slow, null, t0, dt)
        assertTrue(r.lines.any { it.value == "not in the record" } || r.summary.contains("No rail"), r.toString())
    }

    @Test
    fun railsText() {
        assertEquals(listOf(3.3, 1.8), PowerUp.parseRails("3.3/1.8"))
        assertEquals(listOf(5.0), PowerUp.parseRails(" 5 "))
        assertEquals(listOf(12.0, 3.3), PowerUp.parseRails("12, 3.3"))
        assertEquals(emptyList(), PowerUp.parseRails(""))
        val s = Checks.setup(CheckKind.POWERUP, null, LogicFamily.LVCMOS33, listOf(3.3, 1.8))
        assertEquals(1.0, s.voltsPerDiv)
        assertTrue(s.both && s.single)
        assertEquals(0.99, s.triggerLevel, 1e-9)
    }
}

class PowerUpDemoTest {
    @Test
    fun theDemoBoard() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = Checks.setup(CheckKind.POWERUP, null, LogicFamily.LVCMOS33, listOf(3.3, 1.8))
            engine.setChannelEnabled(2, true)
            for (ch in 1..2) {
                engine.setCoupling(ch, false)
                engine.setChannelScale(ch, s.voltsPerDiv)
                engine.setChannelOffset(ch, -3 * s.voltsPerDiv)
            }
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerSource(1)
            engine.setTriggerSlope(true)
            engine.setTriggerLevel(s.triggerLevel)
            engine.setTriggerPosition(s.triggerPositionPercent)
            for ((board, verdict) in listOf("GOOD" to Verdict.GOOD, "DIP" to Verdict.BAD, "OVER" to Verdict.BAD)) {
                engine.command("DEMO:RAILS $board")
                kotlinx.coroutines.delay(400)
                val seq = engine.frame.value?.seq ?: 0
                engine.single()
                val f = kotlinx.coroutines.withTimeout(15000) {
                    engine.frame.first { it != null && it.seq > seq && it.kind == org.openosc.core.model.FrameKind.WAVE && it.trace(2) != null }
                }!!
                val a = f.trace(1)!!
                val b = f.trace(2)!!
                val c = PowerUp.check(a.min, b.min, a.t0, a.dt, listOf(3.3, 1.8))
                assertEquals(verdict, c.verdict, "$board ${a.count} at ${a.dt}: $c")
                engine.run()
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
