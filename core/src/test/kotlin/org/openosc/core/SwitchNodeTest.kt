package org.openosc.core

import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.SwitchNode
import org.openosc.core.analysis.Verdict
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SwitchNodeTest {
    private val rnd = java.util.Random(7)

    /** [n] samples from 10 % before the trigger, at 8-bit steps of 2 V/div with a little noise. */
    private fun capture(n: Int, dt: Double, f: (Double) -> Double): FloatArray {
        val lsb = 2.0 * 3 / 80
        val t0 = -0.1 * n * dt
        return FloatArray(n) { i -> (Math.round((f(t0 + i * dt) + 0.03 * rnd.nextGaussian()) / lsb) * lsb).toFloat() }
    }

    // The stopped record at 20 µs/div (16K points) and the screen frame (2742 points on 200 µs).
    private val recordDt = 400e-6 / 16384
    private val screenDt = 200e-6 / 2742

    @Test
    fun aSteadyBuckInContinuousMode() {
        for (dt in listOf(recordDt, screenDt)) {
            val n = if (dt == recordDt) 16384 else 2742
            val r = assertNotNull(SwitchNode.analyze(capture(n, dt) { SwitchNode.demoNode("GOOD", it) }, dt))
            assertEquals(500e3, r.frequency, 2.5e3)
            assertEquals(0.44, r.duty, 0.015)
            assertEquals(12.0, r.high, 0.2)
            assertEquals(0.0, r.low, 0.15)
            assertFalse(r.dcm, "dt $dt: $r")
            assertEquals(0, r.skipped)
            assertNull(r.loopFrequency, "dt $dt: $r")
            val c = SwitchNode.check(capture(n, dt) { SwitchNode.demoNode("GOOD", it) }, dt, 12.0, 5.0)
            assertEquals(Verdict.GOOD, c.verdict, c.toString())
            assertTrue(c.lines.any { it.label == "Duty against Vout/Vin" && it.verdict == Verdict.GOOD }, c.toString())
        }
    }

    @Test
    fun discontinuousModeRingsAroundTheOutput() {
        for (dt in listOf(recordDt, screenDt)) {
            val n = if (dt == recordDt) 16384 else 2742
            val r = assertNotNull(SwitchNode.analyze(capture(n, dt) { SwitchNode.demoNode("DCM", it) }, dt))
            assertTrue(r.dcm, "dt $dt: $r")
            assertEquals(0.2, r.duty, 0.015)
            // The current runs dry 48 % into the period; the ring fills the rest but the start
            // (still near 0 V) and the guard before the next edge.
            assertEquals(0.46, r.dcmFraction, 0.06)
            assertEquals(5.0, assertNotNull(r.ringLevel), 0.8)
            assertEquals(2e6, assertNotNull(r.ringFrequency, "dt $dt: $r"), 0.3e6)
            assertNull(r.loopFrequency)
            val c = SwitchNode.check(capture(n, dt) { SwitchNode.demoNode("DCM", it) }, dt, 12.0, 5.0)
            assertEquals(Verdict.GOOD, c.verdict, c.toString())
            assertTrue(c.lines.any { it.value.startsWith("DCM") }, c.toString())
        }
    }

    @Test
    fun skippedPulsesAreCounted() {
        val r = assertNotNull(SwitchNode.analyze(capture(16384, recordDt) { SwitchNode.demoNode("SKIP", it) }, recordDt))
        assertEquals(500e3, r.frequency, 2.5e3)
        // One in four of the 200 periods on screen.
        assertEquals(50.0, r.skipped.toDouble(), 3.0)
        assertEquals(4e-6, r.longestGap, 0.1e-6)
        val c = SwitchNode.check(capture(16384, recordDt) { SwitchNode.demoNode("SKIP", it) }, recordDt, 12.0, 5.0)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.summary.contains("skipped"), c.summary)
    }

    @Test
    fun anOscillatingLoopIsFound() {
        for (dt in listOf(recordDt, screenDt)) {
            val n = if (dt == recordDt) 16384 else 2742
            val r = assertNotNull(SwitchNode.analyze(capture(n, dt) { SwitchNode.demoNode("LOOP", it) }, dt))
            assertEquals(15e3, assertNotNull(r.loopFrequency, "dt $dt: $r"), 2e3)
            assertEquals(0.08, r.loopSwing, 0.015)
            val c = SwitchNode.check(capture(n, dt) { SwitchNode.demoNode("LOOP", it) }, dt, 12.0, 5.0)
            assertEquals(Verdict.BAD, c.verdict, c.toString())
            assertTrue(c.summary.contains("control loop oscillates"), c.summary)
        }
    }

    @Test
    fun aSmallSwingIsNotTakenForTheSamplingsSteps() {
        // Sampling steps of the edges against a 2 µs period beat slowly; that is no loop swing.
        for (period in listOf(2.0003e-6, 1.9871e-6, 2.0512e-6)) {
            val r = assertNotNull(
                SwitchNode.analyze(
                    capture(2742, screenDt) { t ->
                        val x = ((t % period) + period) % period
                        if (x < 0.44 * period) 12.0 else 0.0
                    },
                    screenDt,
                ),
            )
            assertNull(r.loopFrequency, "period $period: $r")
        }
    }

    @Test
    fun aBoostGivesItsInputFromTheDuty() {
        // 12 → 24 V boost at 100 kHz: the node is low while the switch is on, at Vout + a diode drop otherwise.
        val c = SwitchNode.check(
            capture(16384, recordDt) { t ->
                val x = ((t % 10e-6) + 10e-6) % 10e-6
                if (x < 5e-6) 0.1 else 24.5
            },
            recordDt, null, 24.0,
        )
        val line = assertNotNull(c.lines.firstOrNull { it.label == "Input (from the duty)" }, c.toString())
        assertTrue(line.value.startsWith("12.2") || line.value.startsWith("12.3"), line.value)
    }

    @Test
    fun aWeakHighSideIsFlagged() {
        val c = SwitchNode.check(capture(16384, recordDt) { SwitchNode.demoNode("GOOD", it) * 0.8 }, recordDt, 12.0, 4.0)
        assertEquals(Verdict.WARN, c.verdict, c.toString())
        assertTrue(c.summary.contains("does not reach the input"), c.summary)
    }

    @Test
    fun noSwitchingGivesNothing() {
        assertNull(SwitchNode.analyze(capture(4096, recordDt) { 5.0 + 0.01 * sin(2 * PI * 1e3 * it) }, recordDt))
        assertEquals(Verdict.INFO, SwitchNode.check(capture(4096, recordDt) { 5.0 }, recordDt, 12.0, 5.0).verdict)
    }

    @Test
    fun theSetupShowsTheInputAndAHundredPeriods() {
        val s = Checks.setup(CheckKind.SWITCHER, 12.0, LogicFamily.LVCMOS33)
        assertEquals(2.0, s.voltsPerDiv)
        assertEquals(-6.0, assertNotNull(s.offset))
        assertEquals(20e-6, s.secondsPerDiv)
        assertEquals(6.0, s.triggerLevel)
    }
}
