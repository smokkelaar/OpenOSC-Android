package org.openosc.core

import org.openosc.core.analysis.BatteryIr
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BatteryIrTest {
    private val rnd = Random(12)
    private val n = 16384
    private val dt = 10.0 / n

    /** 10 s rolling at 8-bit steps of 1 V/div, with the noise that spreads readings over a code or two. */
    private fun capture(start: Double = 0.3, f: (Double) -> Double): FloatArray {
        val lsb = 3.0 / 80
        return FloatArray(n) { i -> (Math.round((f(start + i * dt) + 0.02 * java.util.Random(rnd.nextLong()).nextGaussian()) / lsb) * lsb).toFloat() }
    }

    @Test
    fun theDemoCell() {
        val r = assertNotNull(BatteryIr.analyze(capture { BatteryIr.demoCell(it) }, dt, 2.2))
        assertEquals(3.9, r.open, 0.01)
        assertEquals(1.73, r.current, 0.03)
        assertEquals(0.035, r.ohmicOn, 0.008)
        assertEquals(0.035, r.ohmicOff!!, 0.008)
        assertEquals(0.06, r.total, 0.01)
        assertEquals(1.5, r.loadTime!!, 0.02)
        val c = BatteryIr.check(capture { BatteryIr.demoCell(it) }, dt, 2.2)
        assertEquals(Verdict.INFO, c.verdict, c.toString())
        assertTrue(c.summary.startsWith("Internal resistance 3"), c.summary)
    }

    @Test
    fun loadStillOnAndNoStep() {
        // The record ends while the load is still on.
        val r = assertNotNull(BatteryIr.analyze(capture { if (it < 5) 3.9 else 3.8 }, dt, 2.0))
        assertNull(r.loadTime)
        assertNull(r.ohmicOff)
        assertEquals(0.1 / 1.9, r.ohmicOn, 0.006)
        assertEquals(Verdict.INFO, BatteryIr.check(capture { 3.9 }, dt, 2.2).verdict)
        assertTrue(BatteryIr.check(capture { 3.9 }, dt, 2.2).summary.startsWith("Waiting"))
        assertTrue(BatteryIr.check(capture { 3.9 }, dt, null).summary.startsWith("Enter the load"))
        assertEquals(2.2 to 3.7, BatteryIr.parse("2.2/3.7"))
        val s = Checks.setup(CheckKind.BATTERY, 12.6, LogicFamily.LVCMOS33)
        assertEquals(2.0, s.voltsPerDiv)
        assertEquals(-8.0, s.offset!!, 1e-9)
    }
}
