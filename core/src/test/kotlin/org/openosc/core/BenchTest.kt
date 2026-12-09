package org.openosc.core

import org.openosc.core.dmm.BandColor
import org.openosc.core.dmm.DischargeTest
import org.openosc.core.dmm.ESeries
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dmm.ResistorCode
import org.openosc.core.dmm.SortResult
import org.openosc.core.dmm.ToleranceCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BenchTest {
    @Test
    fun eSeriesAndColours() {
        val (v, d) = ESeries.E24.nearest(4680.0)!!
        assertEquals(4700.0, v, 1e-6)
        assertEquals(-0.43, d, 0.01)
        assertEquals(10_000.0, ESeries.E12.nearest(9_900.0)!!.first, 1e-6)
        assertEquals(1.02e3, ESeries.E96.nearest(1018.0)!!.first, 1e-6)
        assertEquals(listOf(BandColor.YELLOW, BandColor.VIOLET, BandColor.RED, BandColor.GOLD), ResistorCode.bands(4700.0))
        assertEquals(listOf(BandColor.BROWN, BandColor.BLACK, BandColor.BLACK, BandColor.RED, BandColor.BROWN), ResistorCode.bands(10_000.0, 3))
        assertEquals(listOf(BandColor.BLUE, BandColor.GREY, BandColor.GOLD, BandColor.GOLD), ResistorCode.bands(6.8))
        assertEquals(listOf(BandColor.BROWN, BandColor.BLACK, BandColor.BLACK, BandColor.GOLD), ResistorCode.bands(9.96))
    }

    @Test
    fun toleranceAndDischarge() {
        val t = ToleranceCheck(1000.0, 5.0)
        assertEquals(SortResult.PASS, t.judge(1040.0))
        assertEquals(SortResult.HIGH, t.judge(1060.0))
        assertEquals(SortResult.LOW, t.judge(940.0))
        // 1.2 V across 12 Ω = 100 mA for one hour = 100 mAh, 120 mWh.
        val d = DischargeTest(12.0, 1.0)
        for (k in 0..60) d.add(k * 60_000L, MeterFunction.VDC, 1.2)
        assertEquals(100.0, d.state.mAh, 1e-6)
        assertEquals(120.0, d.state.mWh, 1e-6)
        assertEquals(3600.0, d.state.elapsedS, 1e-6)
        repeat(3) { d.add(3_700_000L + it * 1000, MeterFunction.VDC, 0.9) }
        assertTrue(d.state.done)
    }
}
