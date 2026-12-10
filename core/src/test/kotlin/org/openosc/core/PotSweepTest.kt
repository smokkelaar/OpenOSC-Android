package org.openosc.core

import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.PotSweep
import org.openosc.core.analysis.Verdict
import kotlin.math.floor
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PotSweepTest {
    private val rnd = java.util.Random(9)

    /** 10 s rolling at the 8-bit steps of 1 V/div. */
    private fun capture(n: Int, f: (Double) -> Double): FloatArray {
        val dt = 10.0 / n
        val lsb = 3.0 / 80
        return FloatArray(n) { i -> (Math.round((f(0.7 + i * dt) + 0.01 * rnd.nextGaussian()) / lsb) * lsb).toFloat() }
    }

    @Test
    fun aGoodThrottleSensor() {
        for (n in listOf(4096, 16384)) {
            val r = assertNotNull(PotSweep.analyze(capture(n) { PotSweep.demoPot("GOOD", it) }, 10.0 / n))
            assertEquals(0.5, r.min, 0.05)
            assertEquals(4.5, r.max, 0.05)
            assertTrue(r.dropouts.isEmpty(), "$r")
            assertEquals(5.0, r.sweeps.toDouble(), 1.0)
            val c = PotSweep.check(capture(n) { PotSweep.demoPot("GOOD", it) }, 10.0 / n, 5.0)
            assertEquals(Verdict.GOOD, c.verdict, c.toString())
            assertTrue(c.lines.first().value.contains("(10 %)") && Regex("\\((89|90) %\\)").containsMatchIn(c.lines.first().value), c.toString())
        }
    }

    @Test
    fun aWornTrackDropsOutAtTheSameSpot() {
        for (n in listOf(4096, 16384)) {
            val r = assertNotNull(PotSweep.analyze(capture(n) { PotSweep.demoPot("WORN", it) }, 10.0 / n))
            assertTrue(r.dropouts.size >= 4, "$r")
            assertTrue(r.dropouts.all { abs(it.position - 0.63) < 0.03 }, "$r")
            val c = PotSweep.check(capture(n) { PotSweep.demoPot("WORN", it) }, 10.0 / n, 5.0)
            assertEquals(Verdict.BAD, c.verdict, c.toString())
            assertTrue(c.summary.contains("63 %") || c.summary.contains("62 %") || c.summary.contains("64 %"), c.summary)
        }
    }

    @Test
    fun aScratchyTrackIsAWarning() {
        val c = PotSweep.check(
            capture(4096) { t ->
                val h = sin(floor(t / 2e-3) * 12.9898) * 43758.5453
                PotSweep.demoPot("GOOD", t) + 0.25 * (h - floor(h) - 0.5)
            },
            10.0 / 4096, 5.0,
        )
        assertEquals(Verdict.WARN, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Scratchy track"), c.summary)
    }

    @Test
    fun nothingMoves() {
        assertNull(PotSweep.analyze(capture(4096) { 2.5 }, 10.0 / 4096))
        assertEquals(Verdict.INFO, PotSweep.check(capture(4096) { 2.5 }, 10.0 / 4096, 5.0).verdict)
    }

    @Test
    fun theSetupRollsOverTheSupply() {
        val s = Checks.setup(CheckKind.POT, 5.0, LogicFamily.LVCMOS33)
        assertEquals(1.0, s.voltsPerDiv)
        assertEquals(-3.0, assertNotNull(s.offset))
        assertEquals(0.5, s.secondsPerDiv)
    }

    private fun abs(x: Double) = kotlin.math.abs(x)
}
