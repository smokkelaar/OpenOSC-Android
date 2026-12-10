package org.openosc.core

import org.openosc.core.analysis.AmpDistortion
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.Verdict
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AmpDistortionTest {
    private val rnd = java.util.Random(21)
    private val n = 2742
    private val dt = 5e-3 / n

    /** The demo's input: a 1 V sine at 1 kHz with 5 % third harmonic. */
    private fun input(t: Double) = sin(2 * PI * 1e3 * t + 0.4) + 0.05 * sin(3 * (2 * PI * 1e3 * t + 0.4))

    private fun q(x: Double, lsb: Double, noise: Double) = (Math.round((x + noise * rnd.nextGaussian()) / lsb) * lsb).toFloat()

    private fun pair(out: (Double) -> Double): Pair<FloatArray, FloatArray> =
        FloatArray(n) { q(input(it * dt), 0.5 * 3 / 80, 0.01) } to FloatArray(n) { q(out(it * dt), 2.0 * 3 / 80, 0.02) }

    private fun demo(kind: String) = pair { AmpDistortion.demoOut(kind, input(it - 20e-6)) }

    @Test
    fun aCleanAmplifierIsNotBlamedForTheGenerator() {
        val (a, b) = demo("GOOD")
        val r = assertNotNull(AmpDistortion.analyze(a, b, dt))
        assertEquals(1e3, r.frequency, 5.0)
        assertEquals(6.0, r.gain, 0.1)
        assertEquals(-7.2, r.phaseDeg, 1.0)
        assertEquals(0.05, r.thdIn, 0.004)
        assertEquals(0.05, r.thdOut, 0.004)
        assertTrue(r.added < 0.005, "$r")
        assertEquals(AmpDistortion.Cause.NONE, r.cause)
        val c = AmpDistortion.check(a, b, dt)
        assertEquals(Verdict.GOOD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Clean amplifier"), c.summary)
    }

    @Test
    fun crossoverDistortion() {
        val (a, b) = demo("XOVER")
        val r = assertNotNull(AmpDistortion.analyze(a, b, dt))
        assertEquals(AmpDistortion.Cause.CROSSOVER, r.cause, "$r")
        val c = AmpDistortion.check(a, b, dt)
        assertTrue(c.verdict == Verdict.WARN || c.verdict == Verdict.BAD, c.toString())
        assertTrue(c.summary.startsWith("Crossover distortion"), c.summary)
    }

    @Test
    fun clipping() {
        val (a, b) = demo("CLIP")
        val r = assertNotNull(AmpDistortion.analyze(a, b, dt))
        assertEquals(AmpDistortion.Cause.CLIPPING, r.cause, "$r")
        assertTrue(AmpDistortion.check(a, b, dt).summary.contains("clips"))
    }

    @Test
    fun slewRateLimiting() {
        // The output can only move 25 V/ms; the 6 V sine needs 37.7 V/ms at its zero crossings.
        val ideal = DoubleArray(n) { 6.0 * input(it * dt) }
        val y = DoubleArray(n)
        y[0] = ideal[0]
        val step = 25e3 * dt
        for (i in 1 until n) y[i] = y[i - 1] + (ideal[i] - y[i - 1]).coerceIn(-step, step)
        val (a, _) = pair { 0.0 }
        val b = FloatArray(n) { q(y[it], 2.0 * 3 / 80, 0.02) }
        val r = assertNotNull(AmpDistortion.analyze(a, b, dt))
        assertEquals(AmpDistortion.Cause.SLEW, r.cause, "$r")
    }

    @Test
    fun dcOnTheOutput() {
        val (a, b) = demo("DC")
        val c = AmpDistortion.check(a, b, dt)
        assertEquals(Verdict.BAD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("DC on the output"), c.summary)
    }

    @Test
    fun anInvertingAmplifier() {
        val (a, b) = pair { -6.0 * input(it - 20e-6) }
        val r = assertNotNull(AmpDistortion.analyze(a, b, dt))
        assertTrue(r.inverting, "$r")
        assertTrue(r.added < 0.005, "$r")
    }

    @Test
    fun noInput() {
        val (_, b) = demo("GOOD")
        assertNull(AmpDistortion.analyze(FloatArray(n) { 0f }, b, dt))
    }

    @Test
    fun theSetupScalesTheOutput() {
        val s = Checks.setup(CheckKind.AMP, 6.0, LogicFamily.LVCMOS33)
        assertEquals(0.5, s.voltsPerDiv)
        assertEquals(2.0, assertNotNull(s.ch2).voltsPerDiv)
        assertEquals(false, s.ch2!!.ac)
    }
}
