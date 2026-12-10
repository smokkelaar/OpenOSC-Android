package org.openosc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openosc.core.bode.BodeAnalysis
import org.openosc.core.bode.FilterKind
import org.openosc.core.bode.ImpedanceAnalysis
import org.openosc.core.bode.ImpedanceKind
import org.openosc.core.bode.ImpedancePoint
import org.openosc.core.bode.PhoneSweep
import org.openosc.core.bode.PhoneSweepMath
import org.openosc.core.bode.SweepMode
import org.openosc.core.bode.SweepPlan
import org.openosc.core.bode.SweepSample
import org.openosc.core.demo.DemoInstrument
import org.openosc.core.model.FrameKind
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scpi.ScpiSession
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneSweepMathTest {
    @Test
    fun phasorFindsAmplitudeAndPhaseWithOddPeriods() {
        val dt = 1e-5
        val f = 1234.0
        // 4.3 periods, a DC offset and a harmonic: the window and mean removal must cope.
        val n = (4.3 / f / dt).toInt()
        val a = FloatArray(n) { (1.65 + 1.2 * sin(2 * PI * f * it * dt) + 0.1 * sin(6 * PI * f * it * dt)).toFloat() }
        val b = FloatArray(n) { (0.3 * sin(2 * PI * f * it * dt - PI / 3)).toFloat() }
        val pa = PhoneSweepMath.phasor(a, dt, f)
        val pb = PhoneSweepMath.phasor(b, dt, f)
        assertEquals(1.2, pa[2], 0.02)
        assertEquals(0.3, pb[2], 0.01)
        val dph = Math.toDegrees(atan2(pb[1], pb[0]) - atan2(pa[1], pa[0])).let { if (it > 180) it - 360 else if (it < -180) it + 360 else it }
        assertEquals(-60.0, dph, 1.5)
    }

    @Test
    fun frequencyGridAndTimeBase() {
        val f = SweepPlan(startHz = 10.0, stopHz = 10_000.0, pointsPerDecade = 10).frequencies()
        assertEquals(31, f.size)
        assertEquals(10.0, f.first(), 1e-9)
        assertEquals(10_000.0, f.last(), 1e-6)
        assertEquals(100.0, f[10], 1e-6)
        assertEquals(500e-6, PhoneSweepMath.timeScaleFor(1000.0), 1e-12) // 4 periods = 4 ms → 0.4 ms/div → 0.5
        assertEquals(20e-3, PhoneSweepMath.timeScaleFor(20.0), 1e-12)
    }

    @Test
    fun responseAndImpedanceFromRatios() {
        // CH2/CH1 = 0.5∠−90°
        val s = SweepSample(1000.0, 0.0, -0.5, 1.0, 0.5, 0)
        val p = PhoneSweepMath.response(s)
        assertEquals(-6.02, p.gainDb!!, 0.01)
        assertEquals(-90.0, p.phaseDeg!!, 1e-6)
        // Impedance wiring: CH1 on the part, CH2 on the drive. A 100 Ω resistor behind 100 Ω: CH1/CH2 = 0.5.
        val z = PhoneSweepMath.impedance(SweepSample(1000.0, 2.0, 0.0, 0.5, 1.0, 0), 100.0)
        assertEquals(100.0, z.ohms!!, 1e-9)
        assertEquals(0.0, z.phaseDeg!!, 1e-9)
        // A thru calibration with CH2 reading 2 % high and 3° late is divided out.
        val cal = listOf(100.0, 10_000.0).map { f -> SweepSample(f, 1.02 * Math.cos(Math.toRadians(-3.0)), 1.02 * Math.sin(Math.toRadians(-3.0)), 1.0, 1.02, 0) }
        val raw = SweepSample(1000.0, 0.51 * Math.cos(Math.toRadians(-93.0)), 0.51 * Math.sin(Math.toRadians(-93.0)), 1.0, 0.51, 0)
        val c = PhoneSweepMath.response(raw, cal)
        assertEquals(-6.02, c.gainDb!!, 0.01)
        assertEquals(-90.0, c.phaseDeg!!, 0.01)
        // Weak CH2 keeps the gain, drops the phase; no frame drops both.
        assertNull(PhoneSweepMath.response(s.copy(flags = PhoneSweepMath.FLAG_WEAK_CH2)).phaseDeg)
        assertNotNull(PhoneSweepMath.response(s.copy(flags = PhoneSweepMath.FLAG_WEAK_CH2)).gainDb)
        assertNull(PhoneSweepMath.response(s.copy(flags = PhoneSweepMath.FLAG_NO_FRAME)).gainDb)
    }

    private fun sweep(f1: Double, f2: Double, perDecade: Int = 20, z: (Double) -> Pair<Double, Double>): List<ImpedancePoint> =
        SweepPlan(startHz = f1, stopHz = f2, pointsPerDecade = perDecade).frequencies().map { f ->
            val (r, x) = z(f)
            ImpedancePoint(f, hypot(r, x), Math.toDegrees(atan2(x, r)), 0)
        }

    @Test
    fun impedanceKinds() {
        val cap = ImpedanceAnalysis.analyze(sweep(20.0, 20_000.0) { f -> 0.5 to -1 / (2 * PI * f * 10e-6) })!!
        assertEquals(ImpedanceKind.CAPACITOR, cap.kind)
        assertEquals(10e-6, cap.capacitance!!, 0.3e-6)
        assertEquals(0.5, cap.esr!!, 0.1)

        val coil = ImpedanceAnalysis.analyze(sweep(20.0, 20_000.0) { f -> 3.0 to 2 * PI * f * 1e-3 })!!
        assertEquals(ImpedanceKind.INDUCTOR, coil.kind)
        assertEquals(1e-3, coil.inductance!!, 0.03e-3)
        assertEquals(3.0, coil.esr!!, 0.3)

        val res = ImpedanceAnalysis.analyze(sweep(20.0, 20_000.0) { 470.0 to 0.0 })!!
        assertEquals(ImpedanceKind.RESISTOR, res.kind)
        assertEquals(470.0, res.resistance!!, 1e-6)

        // 1 µF with 100 nH and 0.2 Ω: self-resonance at 503 kHz.
        val src = ImpedanceAnalysis.analyze(sweep(10_000.0, 2_000_000.0) { f -> val w = 2 * PI * f; 0.2 to (w * 100e-9 - 1 / (w * 1e-6)) })!!
        assertEquals(ImpedanceKind.SERIES_RESONANCE, src.kind)
        assertEquals(503_292.0, src.resonanceHz!!, 10_000.0)
        assertEquals(0.2, src.esr!!, 0.05)
        assertEquals(1e-6, src.capacitance!!, 0.05e-6)
    }

    @Test
    fun loudspeakerThieleSmall() {
        val re = 6.4
        val fs = 55.0
        val qms = 3.5
        val qes = 0.45
        val res = re * qms / qes
        val pts = sweep(10.0, 20_000.0, perDecade = 40) { f ->
            val y = qms * (f / fs - fs / f)
            val d = 1 + y * y
            (re + res / d) to (2 * PI * f * 0.4e-3 - res * y / d)
        }
        val s = ImpedanceAnalysis.analyze(pts, reOhms = re)!!
        assertEquals(ImpedanceKind.SPEAKER, s.kind)
        val sp = s.speaker!!
        assertEquals(fs, sp.fsHz, 1.5)
        assertEquals(qms, sp.qms, 0.35)
        assertEquals(qes, sp.qes, 0.05)
        assertEquals(qms * qes / (qms + qes), sp.qts, 0.04)
        assertEquals(0.4e-3, sp.leHenry!!, 0.1e-3)
        // Without the meter's Re the sweep's own estimate is close.
        val est = ImpedanceAnalysis.analyze(pts)!!.speaker!!
        assertEquals(re, est.reOhms, 0.8)
    }
}

class PhoneSweepDemoTest {
    private fun <T> withDemo(part: String, sense: Double, block: suspend (PhoneSweep) -> T): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val demo = DemoInstrument()
        val session = ScpiSession(demo)
        val engine = ScopeEngine(session, scope)
        try {
            engine.start()
            withTimeout(5000) { engine.frame.first { it != null && it.kind == FrameKind.WAVE } }
            session.command("DEMO:PART $part,${sense.toInt()}")
            block(PhoneSweep(session, engine, scope))
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    @Test
    fun sweepsTheDemoLowPass() = withDemo("FILTER", 100.0) { sweep ->
        sweep.start(SweepPlan(startHz = 100.0, stopHz = 10_000.0, pointsPerDecade = 5, averages = 1, settleMs = 0))
        val st = withTimeout(60_000) { sweep.state.first { !it.running && it.samples.isNotEmpty() } }
        val pts = st.response()
        assertTrue(pts.size >= 11, "points ${pts.size}, ${st.message}")
        assertTrue(pts.none { it.flags and PhoneSweepMath.FLAG_CLIPPED != 0 }, "clipped: ${pts.filter { it.flags != 0 }}")
        val sum = BodeAnalysis.analyze(pts)!!
        assertEquals(FilterKind.LOW_PASS, sum.kind)
        assertEquals(1000.0, sum.highCornerHz!!, 80.0)
        assertEquals(2, sum.order)
        // Phase at the corner of a second-order low-pass is −90°.
        val near = pts.filter { it.phaseDeg != null }.minBy { kotlin.math.abs(log10(it.freq / 1000.0)) }
        assertEquals(-90.0, near.phaseDeg!!, 12.0)
    }

    @Test
    fun sweepsTheDemoLoudspeaker() = withDemo("SPEAKER", 100.0) { sweep ->
        sweep.start(SweepPlan(startHz = 20.0, stopHz = 2_000.0, pointsPerDecade = 10, averages = 1, settleMs = 0, mode = SweepMode.IMPEDANCE, senseOhms = 100.0))
        val st = withTimeout(90_000) { sweep.state.first { !it.running && it.samples.isNotEmpty() } }
        val z = st.impedance()
        val s = ImpedanceAnalysis.analyze(z, reOhms = 6.4)
        assertNotNull(s, "no analysis: $z")
        assertEquals(ImpedanceKind.SPEAKER, s.kind, "points: ${z.map { "%.0f:%.1f/%.0f".format(it.freq, it.ohms, it.phaseDeg) }}")
        val sp = s.speaker!!
        assertEquals(55.0, sp.fsHz, 4.0)
        assertEquals(3.5, sp.qms, 0.8)
        assertEquals(0.45, sp.qes, 0.1)
        assertTrue(sqrt(sp.f1Hz * sp.f2Hz) in 45.0..65.0)
    }
}

class AcousticSweepTest {
    @Test
    fun demoMicrophoneHearsAClosedBox() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = ScpiSession(DemoInstrument())
        val engine = ScopeEngine(session, scope)
        try {
            engine.start()
            withTimeout(5000) { engine.frame.first { it != null && it.kind == FrameKind.WAVE } }
            session.command("DEMO:PART THRU,100")
            val sweep = PhoneSweep(session, engine, scope)
            sweep.start(SweepPlan(startHz = 10.0, stopHz = 2_000.0, pointsPerDecade = 10, averages = 1, settleMs = 0, mode = SweepMode.ACOUSTIC), tone = org.openosc.core.demo.DemoToneMeter())
            val st = withTimeout(90_000) { sweep.state.first { !it.running && it.samples.isNotEmpty() } }
            val pts = st.response()
            assertTrue(pts.all { it.phaseDeg == null }, "the microphone gives no phase")
            assertEquals(0.0, pts.mapNotNull { it.gainDb }.max(), 1e-9)
            val sum = BodeAnalysis.analyze(pts)!!
            assertEquals(FilterKind.HIGH_PASS, sum.kind)
            // A closed box with Qtc 0.7 is −3 dB near its resonance.
            assertEquals(55.0, sum.lowCornerHz!!, 8.0)
            assertEquals(2, sum.order)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
