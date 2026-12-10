package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.MotorCheck
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MotorCheckTest {
    private val rnd = Random(8)
    private val n = 16384
    private val dt = 0.2 / n

    /** 200 ms at 8-bit steps of 1 V/div. */
    private fun capture(f: (Double) -> Double): FloatArray {
        val lsb = 3.0 / 80
        return FloatArray(n) { i -> (Math.round((f(i * dt) + 0.02 * rnd.nextDouble(-1.0, 1.0)) / lsb) * lsb).toFloat() }
    }

    @Test
    fun aHealthyMotor() {
        val a = capture { MotorCheck.demoLine("GOOD", 1, it) }
        val b = capture { MotorCheck.demoLine("GOOD", 2, it) }
        val r = assertNotNull(MotorCheck.analyze(a, b, dt))
        assertEquals(350.0, r.frequency, 0.5)
        assertEquals(60.0, r.phase, 2.0)
        assertTrue(r.imbalance < 2, "${r.imbalance}")
        val c = MotorCheck.check(a, b, dt, 14)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Balanced windings, 3000 rpm"), c.summary)
        val kv = c.lines.first { it.label == "KV" }.value.substringBefore(" ").toDouble()
        assertEquals(920.0, kv, 50.0)
    }

    @Test
    fun aShortedTurn() {
        val a = capture { MotorCheck.demoLine("SHORT", 1, it) }
        val b = capture { MotorCheck.demoLine("SHORT", 2, it) }
        val c = MotorCheck.check(a, b, dt, 14)
        assertTrue(c.verdict == Verdict.WARN || c.verdict == Verdict.BAD, c.toString())
        assertTrue(c.summary.contains("phase A is weakest"), c.summary)
    }

    @Test
    fun clippedSwappedAndEmpty() {
        // The ADC saturates: every sample past its range reads the same code.
        val a = capture { MotorCheck.demoLine("GOOD", 1, it) }.map { it.coerceIn(-2f, 2f) }.toFloatArray()
        val b = capture { MotorCheck.demoLine("GOOD", 2, it) }.map { it.coerceIn(-2f, 2f) }.toFloatArray()
        val c = MotorCheck.check(a, b, dt, 14)
        assertTrue(c.summary.contains("clipped"), c.summary)
        // Probes swapped: B–C leads instead of lagging, still 60° apart.
        val r = MotorCheck.analyze(capture { MotorCheck.demoLine("GOOD", 2, it) }, capture { MotorCheck.demoLine("GOOD", 1, it) }, dt)!!
        assertEquals(-60.0, r.phase, 2.0)
        assertNull(MotorCheck.analyze(capture { 0.0 }, capture { 0.0 }, dt))
        assertTrue(MotorCheck.check(a, b, dt, null).lines.any { it.value.startsWith("enter the magnet poles") })
    }
}

class MotorDemoTest {
    @Test
    fun theDemoMotor() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = Checks.setup(CheckKind.MOTOR, null, LogicFamily.LVCMOS33)
            engine.setChannelEnabled(2, true)
            for (ch in 1..2) {
                engine.setCoupling(ch, false)
                engine.setChannelScale(ch, s.voltsPerDiv)
                engine.setChannelOffset(ch, s.offset!!)
            }
            engine.setTimeScale(s.secondsPerDiv)
            engine.setTriggerSource(1)
            engine.setTriggerLevel(s.triggerLevel)
            for ((mode, good) in listOf("GOOD" to true, "SHORT" to false)) {
                engine.command("DEMO:MOTOR $mode")
                kotlinx.coroutines.delay(400)
                val seq = engine.frame.value?.seq ?: 0
                val f = kotlinx.coroutines.withTimeout(8000) {
                    engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE && it.trace(2) != null }
                }!!
                val a = f.trace(1)!!
                val b = f.trace(2)!!
                val c = MotorCheck.check(a.min, b.min, a.dt, 14)
                assertEquals(good, c.verdict == Verdict.GOOD, "$mode ${a.count} at ${a.dt}: $c")
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
