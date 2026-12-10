package org.openosc.core

import org.openosc.core.analysis.CamCrank
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CamCrankTest {
    private val rnd = java.util.Random(11)

    private fun capture(n: Int, dt: Double, f: (Double) -> Double): FloatArray {
        val lsb = 2.0 * 3 / 80
        return FloatArray(n) { i -> (Math.round((f((i - n / 2) * dt) + 0.02 * rnd.nextGaussian()) / lsb) * lsb).toFloat() }
    }

    private val screen = 2742 to 0.2 / 2742
    private val record = 16384 to 0.4 / 16384

    private fun result(late: Double, size: Pair<Int, Double> = screen): CamCrank.Result? {
        val (n, dt) = size
        return CamCrank.analyze(capture(n, dt) { CamCrank.demoCrank(it) }, capture(n, dt) { CamCrank.demoCam(it, late) }, dt)
    }

    @Test
    fun theDemoEngine() {
        for (size in listOf(screen, record)) {
            val r = assertNotNull(result(0.0, size))
            assertEquals(60, r.wheel.slots)
            assertEquals(2, r.wheel.missing)
            assertEquals(850.0, r.rpm, 5.0)
            val rise = assertNotNull(r.edges.firstOrNull { it.rising }, "$r")
            assertEquals(40.0, rise.angle, 1.0)
            val fall = assertNotNull(r.edges.firstOrNull { !it.rising }, "$r")
            assertEquals(400.0, fall.angle, 1.0)
            assertTrue(r.edges.all { it.spread < 1.0 }, "$r")
        }
        val (n, dt) = screen
        val c = CamCrank.check(capture(n, dt) { CamCrank.demoCrank(it) }, capture(n, dt) { CamCrank.demoCam(it) }, dt, null)
        assertEquals(Verdict.INFO, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("First cam rising edge 40."), c.summary)
    }

    @Test
    fun againstTheKnownGoodAngle() {
        val (n, dt) = screen
        fun verdict(late: Double) = CamCrank.check(capture(n, dt) { CamCrank.demoCrank(it) }, capture(n, dt) { CamCrank.demoCam(it, late) }, dt, 40.0)
        assertEquals(Verdict.GOOD, verdict(0.0).verdict, verdict(0.0).toString())
        val stretched = verdict(4.0)
        assertEquals(Verdict.WARN, stretched.verdict, stretched.toString())
        assertTrue(stretched.summary.contains("stretched chain"), stretched.summary)
        val jumped = verdict(12.0)
        assertEquals(Verdict.BAD, jumped.verdict, jumped.toString())
        assertTrue(jumped.summary.contains("2 teeth") && jumped.summary.contains("late"), jumped.summary)
        val early = verdict(-6.0)
        assertTrue(early.summary.contains("early") && early.summary.contains("1 tooth "), early.summary)
    }

    @Test
    fun theCycleStartsAtTheGapWhereTheCamIsLow() {
        // A window from 300° to 500°: low at the first gap, high at the second.
        val (n, dt) = record
        val r = assertNotNull(
            CamCrank.analyze(
                capture(n, dt) { CamCrank.demoCrank(it) },
                capture(n, dt) { t ->
                    var x = (t / (2 * 60.0 / 850.0)) % 1.0
                    if (x < 0) x += 1.0
                    if (x * 720 in 300.0..500.0) 5.0 else 0.1
                },
                dt,
            ),
        )
        assertEquals(300.0, r.edges.first { it.rising }.angle, 1.0)
        assertEquals(500.0, r.edges.first { !it.rising }.angle, 1.0)
    }

    @Test
    fun noCamSignal() {
        val (n, dt) = screen
        assertNull(CamCrank.analyze(capture(n, dt) { CamCrank.demoCrank(it) }, capture(n, dt) { 0.1 }, dt))
        val c = CamCrank.check(capture(n, dt) { CamCrank.demoCrank(it) }, capture(n, dt) { 0.1 }, dt, null)
        assertTrue(c.summary.startsWith("No camshaft edges"), c.summary)
        val none = CamCrank.check(capture(n, dt) { 0.0 }, capture(n, dt) { 0.1 }, dt, null)
        assertTrue(none.summary.startsWith("Waiting for the crankshaft"), none.summary)
    }

    @Test
    fun theSetupUsesBothChannels() {
        val s = Checks.setup(CheckKind.CAMCRANK, null, LogicFamily.LVCMOS33)
        assertTrue(s.ac)
        val ch2 = assertNotNull(s.ch2)
        assertEquals(false, ch2.ac)
        assertEquals(-6.0, ch2.offset)
        assertEquals(20e-3, s.secondsPerDiv)
    }
}
