package org.openosc.core

import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dsp.Measurement
import org.openosc.core.dsp.MeasurementSet
import org.openosc.core.testplan.StepKind
import org.openosc.core.testplan.TestPlanText
import org.openosc.core.testplan.TestRun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TestPlanTest {
    @Test
    fun parsesTheTextFormat() {
        val p = TestPlanText.parse(TestPlanText.EXAMPLE)
        assertTrue(p.errors.isEmpty(), p.errors.toString())
        assertEquals("Example: 5 V board", p.plan.name)
        assertEquals(6, p.plan.steps.size)
        val s0 = p.plan.steps[0]
        assertEquals(StepKind.METER, s0.kind)
        assertEquals(MeterFunction.VDC, s0.function)
        assertEquals(4.75, s0.min!!, 1e-12)
        assertEquals(5.25, s0.max!!, 1e-12)
        assertEquals("5 V rail at TP1", s0.name)
        val ohm = p.plan.steps[2]
        assertNull(ohm.min)
        assertEquals(2.0, ohm.max!!, 1e-12)
        val xtal = p.plan.steps[3]
        assertEquals(Measurement.FREQ, xtal.measurement)
        assertEquals(7.9e6, xtal.min!!, 1.0)
        assertEquals(StepKind.CHECK, p.plan.steps[5].kind)
        // Round trip.
        val again = TestPlanText.parse(TestPlanText.format(p.plan))
        assertEquals(p.plan, again.plan)
        // Mistakes are reported per line, the rest still loads.
        val bad = TestPlanText.parse("METER XYZ 1 2 | nope\nSCOPE CH3 FREQ 1 2\nMETER V 4k7 - | fine")
        assertEquals(2, bad.errors.size)
        assertEquals(1, bad.plan.steps.size)
        assertEquals(4700.0, bad.plan.steps[0].min!!, 1e-9)
    }

    private fun meas(m: Measurement, v: Double) = MeasurementSet(DoubleArray(Measurement.entries.size) { if (it == m.ordinal) v else Double.NaN })

    @Test
    fun runsHandsFree() {
        val run = TestRun(TestPlanText.parse(TestPlanText.EXAMPLE).plan) { 1000L }
        // Wrong function: ignored until the meter is on V DC.
        repeat(6) { assertNull(run.offerMeter(MeterFunction.OHM, 5.0, false)) }
        // Probes lifted: near zero is not a reading.
        repeat(6) { assertNull(run.offerMeter(MeterFunction.VDC, 0.01, false)) }
        var r = (1..6).firstNotNullOfOrNull { run.offerMeter(MeterFunction.VDC, 5.02, false) }
        assertNotNull(r)
        assertEquals(true, r.pass)
        assertEquals(1, run.index)
        // The 3.3 V step does not take the 5 V point the probes still sit on.
        repeat(6) { assertNull(run.offerMeter(MeterFunction.VDC, 5.02, false)) }
        r = (1..6).firstNotNullOfOrNull { run.offerMeter(MeterFunction.VDC, 3.55, false) }
        assertEquals(false, r!!.pass)
        // Ohms: open is overload, a short reads 0.3 Ω and passes.
        repeat(3) { assertNull(run.offerMeter(MeterFunction.OHM, null, true)) }
        r = (1..6).firstNotNullOfOrNull { run.offerMeter(MeterFunction.OHM, 0.3, false) }
        assertEquals(true, r!!.pass)
        // Scope: the crystal at 8.000 MHz settles over five frames.
        r = (1..8).firstNotNullOfOrNull { run.offerScope(mapOf(1 to meas(Measurement.FREQ, 8.0e6))) }
        assertEquals(true, r!!.pass)
        assertNull(run.offerMeter(MeterFunction.VDC, 5.0, false))
        run.skip()
        assertFalse(run.done)
        run.answer(true)
        assertTrue(run.done)
        assertEquals(4, run.passed)
        assertEquals(1, run.failed)
        assertEquals(1, run.skipped)
        val csv = run.csv()
        assertTrue(csv.contains("5 V rail at TP1"))
        assertTrue(csv.contains("FAIL"))
        assertTrue(csv.lines().last { it.isNotBlank() }.startsWith("summary,4 passed 1 failed 1 skipped"))
        run.back()
        assertEquals(5, run.index)
        assertNull(run.results()[5])
    }
}
