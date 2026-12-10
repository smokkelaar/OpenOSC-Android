package org.openosc.core

import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.Ignition
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.Verdict
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IgnitionTest {
    private val rnd = java.util.Random(5)

    /** Half the samples before the spike, at the 8-bit steps of 50 V/div with some noise. */
    private fun capture(n: Int, dt: Double, f: (Double) -> Double): FloatArray {
        val lsb = 50.0 * 3 / 80
        return FloatArray(n) { i -> (Math.round((f((i - n / 2) * dt) + 0.3 * rnd.nextGaussian()) / lsb) * lsb).toFloat() }
    }

    private val screen = 2742 to 10e-3 / 2742
    private val record = 16384 to 20e-3 / 16384

    @Test
    fun aHealthyCoil() {
        for ((n, dt) in listOf(screen, record)) {
            val r = assertNotNull(Ignition.analyze(capture(n, dt) { Ignition.demoPrimary(it) }, dt))
            assertEquals(14.1, r.battery, 1.0)
            assertTrue(r.peak in 250.0..330.0, "$r")
            assertEquals(3.5e-3, assertNotNull(r.dwell, "$r"), 0.1e-3)
            assertEquals(2.3e-3, assertNotNull(r.currentLimit, "$r"), 0.15e-3)
            assertEquals(1.53e-3, assertNotNull(r.burnTime, "$r"), 0.08e-3)
            assertEquals(38.5, assertNotNull(r.burnVoltage), 2.5)
            assertEquals(3.0, assertNotNull(r.burnSlope), 3.0)
            assertTrue(r.oscillations >= 3, "$r")
            assertEquals(8e3, assertNotNull(r.ringFrequency), 1e3)
            val c = Ignition.check(capture(n, dt) { Ignition.demoPrimary(it) }, dt)
            assertEquals(Verdict.GOOD, c.verdict, c.toString())
            assertTrue(c.summary.startsWith("Healthy coil and spark"), c.summary)
        }
    }

    @Test
    fun shortedTurnsDampTheRinging() {
        for ((n, dt) in listOf(screen, record)) {
            val r = assertNotNull(Ignition.analyze(capture(n, dt) { Ignition.demoPrimary(it, weak = true) }, dt))
            assertTrue(r.oscillations <= 2, "$r")
            val c = Ignition.check(capture(n, dt) { Ignition.demoPrimary(it, weak = true) }, dt)
            assertEquals(Verdict.WARN, c.verdict, c.toString())
            assertTrue(c.summary.contains("shorted turns"), c.summary)
        }
    }

    @Test
    fun noSparkLineIsBad() {
        // An open secondary: the energy rings in the primary at once, no spark burns.
        val (n, dt) = record
        val c = Ignition.check(
            capture(n, dt) { t ->
                when {
                    t < -3e-3 -> 14.1
                    t < 0 -> 0.8
                    t < 4e-6 -> 0.8 + 300 * t / 4e-6
                    else -> 14.1 + 286 * exp(-t / 150e-6) * cos(2 * PI * 25e3 * t)
                }
            },
            dt,
        )
        assertEquals(Verdict.BAD, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("No spark line"), c.summary)
    }

    @Test
    fun aShortSparkIsFlagged() {
        val (n, dt) = record
        val c = Ignition.check(
            capture(n, dt) { t ->
                when {
                    t < -3e-3 -> 14.1
                    t < 0 -> 0.8
                    t < 4e-6 -> 0.8 + 380 * t / 4e-6
                    t < 0.5e-3 -> 45 + (380 - 45) * exp(-(t - 4e-6) / 8e-6)
                    else -> 14.1 + 31 * exp(-(t - 0.5e-3) / 300e-6) * cos(2 * PI * 8e3 * (t - 0.5e-3))
                }
            },
            dt,
        )
        assertEquals(Verdict.WARN, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Short spark"), c.summary)
    }

    @Test
    fun noSpikeMeansWaiting() {
        val (n, dt) = screen
        assertNull(Ignition.analyze(capture(n, dt) { 14.1 }, dt))
        assertEquals(Verdict.INFO, Ignition.check(capture(n, dt) { 14.1 }, dt).verdict)
    }

    @Test
    fun theSetupShowsTheSpikeAndTheDwell() {
        val s = Checks.setup(CheckKind.IGNITION, null, LogicFamily.LVCMOS33)
        assertEquals(50.0, s.voltsPerDiv)
        assertEquals(-150.0, assertNotNull(s.offset))
        assertTrue(s.normal && s.triggerRising)
        assertEquals(100.0, s.triggerLevel)
    }
}
