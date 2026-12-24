package org.openosc.core

import org.openosc.core.dmm.Capability
import org.openosc.core.dmm.Conversion
import org.openosc.core.dmm.ConversionKind
import org.openosc.core.dmm.EventTimer
import org.openosc.core.dmm.LevelReference
import org.openosc.core.dmm.LoggedReading
import org.openosc.core.dmm.LongTrend
import org.openosc.core.dmm.MeterCsv
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dmm.Rtd
import org.openosc.core.dmm.RunningStats
import org.openosc.core.dmm.Speech
import org.openosc.core.scope.Units
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversionTest {
    private fun Conversion.of(f: MeterFunction, v: Double) = convert(f, v)

    @Test
    fun platinumAgainstTheIecTable() {
        // IEC 60751 table values for Pt100.
        for ((t, r) in listOf(-200.0 to 18.52, -100.0 to 60.26, 0.0 to 100.0, 100.0 to 138.51, 200.0 to 175.86, 850.0 to 390.48)) {
            assertEquals(r, Rtd.ohms(t, 100.0), 0.006, "$t °C")
            assertEquals(t, Rtd.celsius(Rtd.ohms(t, 100.0), 100.0)!!, 1e-6, "$t °C")
        }
        val pt1000 = Conversion(ConversionKind.RTD, rtdOhms = 1000.0, leadOhms = 1.5)
        assertEquals(100.0, pt1000.of(MeterFunction.OHM, 1385.055 + 1.5).value!!, 0.01)
        assertNull(pt1000.of(MeterFunction.OHM, 100.0).value)
        assertEquals("OUT OF RANGE", pt1000.of(MeterFunction.OHM, 100.0).tag)
        assertTrue(pt1000.appliesTo(MeterFunction.OHM))
        assertFalse(pt1000.appliesTo(MeterFunction.VDC))
    }

    @Test
    fun thermistor() {
        val c = Conversion(ConversionKind.NTC)
        assertEquals(25.0, c.of(MeterFunction.OHM, 10_000.0).value!!, 1e-9)
        assertEquals(60.0, c.of(MeterFunction.OHM, c.ntcResistance(60.0)).value!!, 1e-9)
        assertNull(c.of(MeterFunction.OHM, 0.0).value)
    }

    @Test
    fun currentLoop() {
        val c = Conversion(ConversionKind.LOOP, loopLow = -40.0, loopHigh = 100.0, loopUnit = "°C")
        assertEquals(-40.0, c.of(MeterFunction.ADC, 4e-3).value!!, 1e-9)
        assertEquals(30.0, c.of(MeterFunction.ADC, 12e-3).value!!, 1e-9)
        assertNull(c.of(MeterFunction.ADC, 12e-3).tag)
        assertEquals("LOW", c.of(MeterFunction.ADC, 3.8e-3).tag)
        assertEquals("FAULT LOW", c.of(MeterFunction.ADC, 3.5e-3).tag)
        assertEquals("HIGH", c.of(MeterFunction.ADC, 20.5e-3).tag)
        assertEquals("FAULT HIGH", c.of(MeterFunction.ADC, 21.5e-3).tag)
        val open = c.of(MeterFunction.ADC, 0.2e-3)
        assertNull(open.value)
        assertEquals("LOOP OPEN", open.tag)
        // A flow transmitter over a differential pressure: half the flow at a quarter of the span.
        assertEquals(50.0, Conversion(ConversionKind.LOOP, loopSquareRoot = true).of(MeterFunction.ADC, 8e-3).value!!, 1e-9)
        val zero = Conversion(ConversionKind.LOOP, loopFromZero = true).of(MeterFunction.ADC, 0.0)
        assertEquals(0.0, zero.value!!, 1e-9)
        assertNull(zero.tag)
    }

    @Test
    fun levels() {
        val c = Conversion(ConversionKind.LEVEL)
        assertEquals(0.0, c.of(MeterFunction.VAC, 0.7746).value!!, 0.001)
        assertEquals(4.0, c.of(MeterFunction.VAC, 1.2277).value!!, 0.01)
        assertEquals(-6.02, c.copy(level = LevelReference.DBV).of(MeterFunction.VAC, 0.5).value!!, 0.001)
        assertEquals(0.0, c.copy(level = LevelReference.DBM, levelOhms = 50.0).of(MeterFunction.VAC, 0.22361).value!!, 0.001)
        assertNull(c.of(MeterFunction.VAC, 0.0).value)
    }

    @Test
    fun scaleAndCorrection() {
        val clamp = Conversion(ConversionKind.LINEAR, factor = 100.0, unit = "A")
        assertEquals(12.5, clamp.of(MeterFunction.VDC, 0.125).value!!, 1e-9)
        assertEquals("A", clamp.of(MeterFunction.VDC, 0.125).unit)
        assertEquals("V", Conversion(ConversionKind.LINEAR).of(MeterFunction.VDC, 1.0).unit)
        // 1.2 °C in ice water and 98.0 °C in boiling water.
        val two = Conversion(ConversionKind.CORRECT, read1 = 1.2, true1 = 0.0, read2 = 98.0, true2 = 100.0)
        assertEquals(0.0, two.of(MeterFunction.TEMP, 1.2).value!!, 1e-9)
        assertEquals(100.0, two.of(MeterFunction.TEMP, 98.0).value!!, 1e-9)
        assertEquals(18.8, two.copy(read2 = null, true2 = null).of(MeterFunction.TEMP, 20.0).value!!, 1e-9)
    }

    @Test
    fun settingsSurviveATrip() {
        val c = Conversion(ConversionKind.LOOP, loopLow = -40.0, loopUnit = "a|b", read2 = 5.0, unit = "bar", factor = 1e-3)
        assertEquals(c.copy(loopUnit = "a/b"), Conversion.decode(c.encode()))
        assertEquals(Conversion(ConversionKind.CORRECT), Conversion.decode(Conversion(ConversionKind.CORRECT).encode()))
        assertEquals(Conversion(), Conversion.decode(null))
        assertEquals(Conversion(), Conversion.decode("rubbish"))
    }

    @Test
    fun readingsTakePrefixesOnlyWhereTheyBelong() {
        assertEquals("0.050 °C", Units.reading(0.05, "°C", 5))
        assertEquals("1234.6 bar", Units.reading(1234.56, "bar", 5))
        assertEquals("50.00 mV", Units.reading(0.05, "V", 4))
        assertEquals("--", Units.reading(null, "dBu", 4))
        assertEquals("21.5 degrees", Speech.number(21.5, "°F"))
        assertEquals("4.012 dBu", Speech.number(4.0123, "dBu"))
    }

    @Test
    fun theLogKeepsTheConvertedUnit() {
        val csv = MeterCsv.toCsv(listOf(LoggedReading(0, MeterFunction.OHM, 21.5, unit = "°C"), LoggedReading(250, MeterFunction.OHM, 108.4)))
        assertTrue("Ω,21.5000,°C," in csv, csv)
        assertTrue("Ω,108.400,Ω," in csv, csv)
    }

    @Test
    fun statisticsKnowWhen() {
        val s = RunningStats()
        for ((i, v) in listOf(2.0, 5.0, 1.0, 5.0).withIndex()) s.add(v, 1000L + i * 500)
        val snap = s.snapshot()
        assertEquals(2000, snap.minAtMs)
        assertEquals(1500, snap.maxAtMs)
        assertEquals(1500, snap.elapsedMs)
    }

    @Test
    fun aDayOfTrendKeepsAShortSpike() {
        val t = LongTrend(capacity = 1000)
        val n = 24 * 3600 * 4
        for (i in 0 until n) t.add(i * 250L, if (i == 100_000) 9.0 else 1.0)
        val c = t.snapshot()
        assertTrue(c.size in 400..1000, "${c.size} columns")
        assertEquals(n, c.sumOf { it.count })
        assertEquals(9.0, c.maxOf { it.max })
        val spike = c.first { it.max == 9.0 }
        assertTrue(100_000 * 250L in spike.atMs..spike.endMs)
        assertEquals((n - 1) * 250L, c.last().endMs)
    }

    @Test
    fun eventsAreCountedAndTimedOnce() {
        val e = EventTimer(limit = 1.0, above = true, hysteresis = 0.1)
        // Noise at the limit does not start a second event.
        val values = listOf(0.0, 1.2, 0.95, 1.1, 0.5, 0.5, 2.0, null, 0.0)
        var st = e.state
        values.forEachIndexed { i, v -> st = e.add(i * 1000L, v) }
        assertEquals(2, st.count)
        assertFalse(st.active)
        assertEquals(5000, st.totalMs)
        assertEquals(listOf(1000L to 4000L, 6000L to 8000L), st.events.map { it.startMs to it.endMs!! })
        assertEquals(1.2, st.events[0].peak)
        val below = EventTimer(limit = 4.75, above = false)
        assertTrue(below.add(0, 4.6).active)
        assertTrue(below.add(1, 4.8).active) // Inside the hysteresis.
        assertFalse(below.add(2, 5.0).active)
        assertEquals(4.6, below.state.events.single().peak)
    }

    @Test
    fun capability() {
        val c = assertNotNull(Capability.of(listOf(9.0, 10.0, 11.0, 10.0, 10.0), 7.0, 13.0))
        assertEquals(1.414, c.cp, 0.001)
        assertEquals(c.cp, c.cpk, 1e-9)
        assertEquals("Capable", c.verdict)
        assertTrue(Capability.of(listOf(11.0, 12.0, 13.0, 12.0, 12.0), 7.0, 13.0)!!.cpk < 0.5)
        assertNull(Capability.of(listOf(1.0, 1.0, 1.0, 1.0, 1.0), 0.0, 2.0))
    }
}
