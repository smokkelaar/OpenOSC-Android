package org.openosc.core

import org.openosc.core.dmm.LoggedReading
import org.openosc.core.dmm.MeterCsv
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dmm.RunningStats
import org.openosc.core.dmm.Speech
import org.openosc.core.dmm.StableDetector
import org.openosc.core.gen.sweepFrequency
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeterToolsTest {
    @Test
    fun runningStats() {
        val s = RunningStats()
        listOf(1.0, 2.0, 3.0, 4.0).forEach(s::add)
        assertEquals(4, s.count)
        assertEquals(1.0, s.min)
        assertEquals(4.0, s.max)
        assertEquals(2.5, s.mean, 1e-12)
        assertEquals(1.2909944, s.stdDev, 1e-6)
        s.reset()
        assertEquals(0, s.count)
    }

    @Test
    fun stableDetectorCapturesEachTestPointOnce() {
        val d = StableDetector(window = 3, relTol = 0.002)
        val got = mutableListOf<Double>()
        val series = listOf(0.1, 2.0, 3.29, 3.30, 3.30, 3.30, 3.30, 3.30, null, 5.0, 5.0, 5.001, 5.0)
        for (v in series) d.offer(v)?.let { got += it }
        assertEquals(2, got.size)
        assertEquals(3.30, got[0], 0.01)
        assertEquals(5.0, got[1], 0.01)
    }

    @Test
    fun stableDetectorRearmsOnABigChange() {
        val d = StableDetector(window = 2)
        assertEquals(1.0, d.offer(1.0) ?: d.offer(1.0))
        assertNull(d.offer(1.0))
        d.offer(2.0)
        assertEquals(2.0, d.offer(2.0))
    }

    @Test
    fun speechAndCsv() {
        assertEquals("3.298 volts", Speech.say(MeterFunction.VDC, 3.2984, false))
        assertEquals("4.698 kilo ohms", Speech.say(MeterFunction.OHM, 4698.0, false))
        assertEquals("100.4 nano farads", Speech.say(MeterFunction.CAP, 100.4e-9, false))
        assertEquals("overload", Speech.say(MeterFunction.OHM, null, true))
        val csv = MeterCsv.toCsv(
            listOf(LoggedReading(0L, MeterFunction.VDC, 1.5), LoggedReading(1500L, MeterFunction.VDC, null, "lifted, probe")),
            ZoneOffset.UTC,
        )
        val lines = csv.trim().lines()
        assertEquals(3, lines.size)
        assertEquals("1970-01-01T00:00:00.000Z,0,0.000,V DC,1.50000,V,", lines[1])
        assertTrue(lines[2].endsWith("OL,V,lifted; probe"))
    }

    @Test
    fun sweepSteps() {
        assertEquals(10.0, sweepFrequency(10.0, 10_000.0, 0, 4, true), 1e-9)
        assertEquals(100.0, sweepFrequency(10.0, 10_000.0, 1, 4, true), 1e-6)
        assertEquals(10_000.0, sweepFrequency(10.0, 10_000.0, 3, 4, true), 1e-6)
        assertEquals(50.0, sweepFrequency(0.0, 100.0, 1, 3, false), 1e-9)
    }
}

class UnitsParseTest {
    @Test
    fun parsesWhatPeopleType() {
        val u = org.openosc.core.scope.Units
        assertEquals(1500.0, u.parse("1.5k")!!, 1e-9)
        assertEquals(2e6, u.parse("2 MHz")!!, 1e-3)
        assertEquals(0.1, u.parse("100m")!!, 1e-12)
        assertEquals(4.7e-6, u.parse("4u7")!!, 1e-15)
        assertEquals(4700.0, u.parse("4k7")!!, 1e-9)
        assertEquals(0.5, u.parse("0,5")!!, 1e-12)
        assertEquals(1e-3, u.parse("1mHz")!!, 1e-12)
        assertEquals(250.0, u.parse("250")!!, 1e-12)
        assertEquals(null, u.parse("abc"))
        assertEquals(2000.0, u.step125(1000.0, 1), 1e-9)
        assertEquals(500.0, u.step125(1000.0, -1), 1e-9)
        assertEquals(5.0, u.step125(2.0, 1), 1e-9)
        assertEquals(10.0, u.step125(5.0, 1), 1e-9)
        assertEquals(2.0, u.step125(3.0, -1), 1e-9)
    }
}

class CsvIoTest {
    @Test
    fun frameCsvRoundTrip() {
        val t1 = org.openosc.core.analysis.DisplayTrace(1, -1e-3, 1e-6, floatArrayOf(0f, 1f, 2f, 3f), null)
        val t2 = org.openosc.core.analysis.DisplayTrace(2, -1e-3, 1e-6, floatArrayOf(0f, 0f, 1f, 1f), floatArrayOf(1f, 1f, 2f, 2f))
        val csv = org.openosc.core.analysis.CsvIo.frameToCsv(mapOf(1 to t1, 2 to t2))
        val lines = csv.trim().lines()
        assertEquals("time_s,CH1_V,CH2_min_V,CH2_max_V", lines[0])
        assertEquals(5, lines.size)
        val back = org.openosc.core.analysis.CsvIo.parseCapture(csv)
        assertEquals(listOf(1, 2), back.map { it.channel })
        assertEquals(1e-6, back[0].dt, 1e-12)
        assertEquals(-1e-3, back[0].t0, 1e-12)
        assertEquals(3f, back[0].v[3])
    }

    @Test
    fun parsesForeignCsvWithHeaderAndComments() {
        val text = "# exported\nTime;Channel 1\n0;0.5\n0.001;0.6\n0.002;0.7\n"
        val t = org.openosc.core.analysis.CsvIo.parseCapture(text)
        assertEquals(1, t.size)
        assertEquals(1, t[0].channel)
        assertEquals(0.001, t[0].dt, 1e-12)
    }
}

class PowerTest {
    @Test
    fun inductiveLoad() {
        val fs = 100_000.0
        val f = 50.0
        val n = 9000 // 4.5 periods: the analysis must cut to whole periods
        val v = FloatArray(n) { (325 * kotlin.math.sin(2 * Math.PI * f * it / fs)).toFloat() }
        // A 100 mV/A clamp: 2 A peak reads 0.2 V peak, lagging 30°.
        val i = FloatArray(n) { (0.2 * kotlin.math.sin(2 * Math.PI * f * it / fs - Math.PI / 6)).toFloat() }
        val r = org.openosc.core.analysis.Power.analyze(v, i, 1 / fs, org.openosc.core.analysis.PowerConfig(ampsPerVolt = 10.0))!!
        assertEquals(229.8, r.vrms, 0.5)
        assertEquals(1.414, r.irms, 0.01)
        assertEquals(281.5, r.real, 1.5)
        assertEquals(0.866, r.powerFactor, 0.003)
        assertEquals(30.0, r.phaseDeg!!, 0.5)
        assertTrue(r.reactive > 150)
        assertEquals(50.0, r.frequency!!, 0.05)
        assertEquals(4, r.periods)
    }
}

class MaskTestTest {
    @Test
    fun passesTheSameWaveAndCatchesAGlitch() {
        val n = 1000
        val dt = 1e-6
        val wave = FloatArray(n) { kotlin.math.sin(2 * Math.PI * it / 250).toFloat() }
        val ref = org.openosc.core.analysis.MaskReference(1, 0.0, dt, wave)
        val same = org.openosc.core.analysis.DisplayTrace(1, 0.0, dt, wave.copyOf(), null)
        val ok = org.openosc.core.analysis.MaskTest.check(mapOf(1 to same), listOf(ref), { 0.5 }, 0.2)!!
        assertTrue(ok.pass)
        assertEquals(n, ok.checked)
        val glitch = wave.copyOf().also { it[600] += 0.5f }
        val bad = org.openosc.core.analysis.MaskTest.check(mapOf(1 to org.openosc.core.analysis.DisplayTrace(1, 0.0, dt, glitch, null)), listOf(ref), { 0.5 }, 0.2)!!
        assertTrue(!bad.pass)
        assertEquals(1, bad.outside)
        assertEquals(1.0, bad.worstDiv, 1e-3)
        assertEquals(600e-6, bad.worstAt!!, 1e-9)
    }
}

class SoftDecodersTest {
    /** Builds a line from (level, seconds) segments at [dt]. */
    private fun line(dt: Double, vararg segs: Pair<Boolean, Double>): FloatArray {
        val out = ArrayList<Float>()
        for ((high, s) in segs) repeat((s / dt).toInt()) { out += if (high) 3.3f else 0f }
        return out.toFloatArray()
    }

    @Test
    fun oneWireResetPresenceAndBytes() {
        val dt = 0.5e-6
        val segs = ArrayList<Pair<Boolean, Double>>()
        segs += true to 50e-6
        segs += false to 500e-6 // reset
        segs += true to 30e-6
        segs += false to 120e-6 // presence
        segs += true to 300e-6
        fun byte(b: Int) {
            for (k in 0 until 8) {
                if (b shr k and 1 == 1) {
                    segs += false to 6e-6
                    segs += true to 64e-6
                } else {
                    segs += false to 60e-6
                    segs += true to 10e-6
                }
            }
        }
        byte(0xCC)
        byte(0x44)
        segs += true to 100e-6
        val v = line(dt, *segs.toTypedArray())
        val items = org.openosc.core.analysis.SoftDecoders.decodeOneWire(v, 0.0, dt, 1.65f)
        assertEquals(
            listOf(org.openosc.core.dsp.DecodedKind.RESET, org.openosc.core.dsp.DecodedKind.PRESENCE, org.openosc.core.dsp.DecodedKind.DATA, org.openosc.core.dsp.DecodedKind.DATA),
            items.map { it.kind },
        )
        assertEquals(listOf(0xCC, 0x44), items.drop(2).map { it.value })
        assertEquals("PRES", items[1].label())
    }

    @Test
    fun necFrameAndRepeat() {
        val dt = 10e-6
        val segs = ArrayList<Pair<Boolean, Double>>()
        segs += true to 2e-3
        segs += false to 9e-3
        segs += true to 4.5e-3
        val address = 0x04
        val command = 0x08
        val bits = address or ((address xor 0xFF) shl 8) or (command shl 16) or ((command xor 0xFF) shl 24)
        for (k in 0 until 32) {
            segs += false to 0.56e-3
            segs += true to if (bits ushr k and 1 == 1) 1.69e-3 else 0.56e-3
        }
        segs += false to 0.56e-3 // stop burst
        segs += true to 40e-3
        segs += false to 9e-3 // repeat
        segs += true to 2.25e-3
        segs += false to 0.56e-3
        segs += true to 5e-3
        val v = line(dt, *segs.toTypedArray())
        val items = org.openosc.core.analysis.SoftDecoders.decodeNec(v, 0.0, dt, 1.65f)
        assertEquals(3, items.size)
        assertEquals(org.openosc.core.dsp.DecodedKind.DEVICE, items[0].kind)
        assertEquals(0x04, items[0].value)
        assertEquals(0x08, items[1].value)
        assertTrue(!items[1].framingError)
        assertEquals("@04", items[0].label())
        assertEquals("RPT", items[2].label())
    }
}

class CurveTracerTest {
    private val fs = 100_000.0
    private val f = 100.0
    private val n = 4000 // 4 periods

    private fun drive(k: Int) = 2.0 * kotlin.math.sin(2 * Math.PI * f * k / fs)

    @Test
    fun resistorAndCapacitor() {
        // 1 kΩ part with a 1 kΩ sense resistor: half the drive across each.
        val v = FloatArray(n) { (drive(it) / 2).toFloat() }
        val r = org.openosc.core.analysis.CurveTracer.analyze(v, v.copyOf(), 1 / fs, f, 1000.0)!!
        assertEquals(org.openosc.core.analysis.ComponentKind.RESISTOR, r.kind)
        assertEquals(1000.0, r.resistance!!, 5.0)
        // 1 µF at 100 Hz: Xc = 1591.5 Ω; the current leads the voltage by 90°.
        val xc = 1 / (2 * Math.PI * f * 1e-6)
        val iAmp = 1e-3
        val vc = FloatArray(n) { (iAmp * xc * kotlin.math.sin(2 * Math.PI * f * it / fs)).toFloat() }
        val vs = FloatArray(n) { (iAmp * 1000.0 * kotlin.math.cos(2 * Math.PI * f * it / fs)).toFloat() }
        val c = org.openosc.core.analysis.CurveTracer.analyze(vc, vs, 1 / fs, f, 1000.0)!!
        assertEquals(org.openosc.core.analysis.ComponentKind.CAPACITOR, c.kind)
        assertEquals(1e-6, c.capacitance!!, 2e-8)
    }

    @Test
    fun diodeAndOpen() {
        // An ideal-ish diode: conducts above 0.6 V.
        val v = FloatArray(n)
        val vs = FloatArray(n)
        for (k in 0 until n) {
            val d = drive(k)
            if (d > 0.6) {
                v[k] = 0.6f
                vs[k] = (d - 0.6).toFloat()
            } else {
                v[k] = d.toFloat()
                vs[k] = 0f
            }
        }
        val r = org.openosc.core.analysis.CurveTracer.analyze(v, vs, 1 / fs, f, 1000.0)!!
        assertEquals(org.openosc.core.analysis.ComponentKind.DIODE, r.kind)
        assertEquals(0.6, r.forwardVoltage!!, 0.05)
        val open = org.openosc.core.analysis.CurveTracer.analyze(FloatArray(n) { drive(it).toFloat() }, FloatArray(n), 1 / fs, f, 1000.0)!!
        assertEquals(org.openosc.core.analysis.ComponentKind.OPEN, open.kind)
    }
}

class ComponentTesterDemoTest {
    private fun measure(part: String, sense: Double, freq: Double = 100.0): org.openosc.core.analysis.ComponentReport = kotlinx.coroutines.runBlocking {
        val s = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        s.commands(listOf("TIM:SCAL 0.005", "SOUR:FUNC SIN", "SOUR:FREQ $freq", "OUTP ON", "DEMO:PART $part,$sense", "WAV:STAR 1", "WAV:STOP 8000", "WAV:POIN 0"))
        val block = s.queryBlock("WAV:FRAM?", 4000, before = listOf("WAV:SNAP"))!!
        val f = org.openosc.core.proto.Parsers.parseFrameBlock(block)!!
        val a = f.trace(1)!!
        val b = f.trace(2)!!
        val av = FloatArray(a.count) { a.min[it] }
        val bv = FloatArray(b.count) { b.min[it] }
        org.openosc.core.analysis.CurveTracer.analyzeNodes(av, bv, a.dt, freq, sense)!!
    }

    @Test
    fun demoPartsAreRecognised() {
        val r = measure("RES", 1000.0)
        assertEquals(org.openosc.core.analysis.ComponentKind.RESISTOR, r.kind)
        assertEquals(1000.0, r.resistance!!, 60.0)
        val c = measure("CAP", 1000.0)
        assertEquals(org.openosc.core.analysis.ComponentKind.CAPACITOR, c.kind)
        assertEquals(1e-6, c.capacitance!!, 0.08e-6)
        val l = measure("IND", 100.0, freq = 200.0)
        assertEquals(org.openosc.core.analysis.ComponentKind.INDUCTOR, l.kind, "phase ${l.phaseDeg}")
        assertEquals(0.1, l.inductance!!, 0.01)
        val d = measure("DIODE", 1000.0)
        assertEquals(org.openosc.core.analysis.ComponentKind.DIODE, d.kind, "nonlinearity ${d.nonlinearity}")
        assertTrue(d.forwardVoltage!! in 0.45..0.75, "vf ${d.forwardVoltage}")
    }

    @Test
    fun averagerTakesTheMajority() {
        val avg = org.openosc.core.analysis.ComponentAverager(5)
        fun rep(kind: org.openosc.core.analysis.ComponentKind, r: Double) = org.openosc.core.analysis.ComponentReport(kind, r, 0.0, r, null, null, null, 0.0)
        avg.add(rep(org.openosc.core.analysis.ComponentKind.RESISTOR, 100.0))
        avg.add(rep(org.openosc.core.analysis.ComponentKind.RESISTOR, 110.0))
        avg.add(rep(org.openosc.core.analysis.ComponentKind.CAPACITOR, 5.0))
        val out = avg.add(rep(org.openosc.core.analysis.ComponentKind.RESISTOR, 105.0))
        assertEquals(org.openosc.core.analysis.ComponentKind.RESISTOR, out.kind)
        assertEquals(105.0, out.resistance!!, 1e-9)
    }
}
