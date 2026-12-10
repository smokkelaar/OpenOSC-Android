package org.openosc.core

import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.Checks as C
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.Verdict as V
import org.openosc.core.dsp.Measurement as M
import org.openosc.core.dsp.MeasurementSet
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChecksTest {
    private fun ms(vararg p: Pair<M, Double>) = MeasurementSet(
        DoubleArray(M.entries.size) { Double.NaN }.also { a -> for ((k, v) in p) a[k.ordinal] = v },
    )

    @Test
    fun rippleAndServoAndFan() {
        val r = C.ripple(ms(M.VPP to 0.3, M.FREQ to 100.0), 12.0)
        assertEquals(V.WARN, r.verdict)
        assertTrue(r.summary.contains("full-wave"), r.summary)
        assertEquals(V.GOOD, C.ripple(ms(M.VPP to 0.02, M.FREQ to 65e3), 5.0).verdict)
        val servo = C.pwm(ms(M.FREQ to 50.0, M.DUTY to 7.5, M.POS_WIDTH to 1.5e-3, M.TOP to 5.0, M.BASE to 0.0))
        assertTrue(servo.summary.startsWith("RC servo"), servo.summary)
        assertTrue(servo.lines.any { it.value.startsWith("50 %") })
        val fan = C.pwm(ms(M.FREQ to 25e3, M.DUTY to 40.0, M.POS_WIDTH to 16e-6, M.TOP to 3.3, M.BASE to 0.0))
        assertTrue(fan.summary.startsWith("PC fan"), fan.summary)
    }

    @Test
    fun oscillatorLogicAndSetup() {
        assertEquals(V.GOOD, C.oscillator(ms(M.FREQ to 16_000_800.0, M.VPP to 1.0), 16e6).verdict)
        val overtone = C.oscillator(ms(M.FREQ to 9_000_000.0, M.VPP to 1.0), 27e6)
        assertEquals(V.BAD, overtone.verdict)
        assertTrue(overtone.summary.contains("1/3"), overtone.summary)
        assertEquals(V.BAD, C.oscillator(ms(M.VPP to 0.005), 16e6).verdict)
        val weak = C.logic(ms(M.TOP to 2.1, M.BASE to 0.1, M.FREQ to 1e5, M.RISE to 3e-7, M.FALL to 3e-7, M.OVERSHOOT to 5.0), LogicFamily.LVCMOS33)
        assertEquals(V.BAD, weak.verdict)
        val good = C.logic(ms(M.TOP to 3.3, M.BASE to 0.05, M.FREQ to 1e5, M.RISE to 2e-8, M.FALL to 2e-8, M.OVERSHOOT to 4.0), LogicFamily.LVCMOS33)
        assertEquals(V.GOOD, good.verdict)
        assertEquals(0.2, C.setup(CheckKind.RIPPLE, 12.0, LogicFamily.LVCMOS33).voltsPerDiv, 1e-12)
        assertEquals(5e-6, C.timeFor(100e3, 3.0), 1e-15)
        assertEquals(1.0, C.ceil125(1.0), 1e-12)
        assertEquals(2.0, C.ceil125(1.2), 1e-12)
    }

    @Test
    fun bounceCount() {
        // High, then a falling edge with three bounces over 2 ms, then low.
        val dt = 10e-6
        val v = FloatArray(1000) { k ->
            val t = k * dt
            when {
                t < 1e-3 -> 3.3f
                t < 1.3e-3 -> 0f
                t < 1.6e-3 -> 3.3f
                t < 2.5e-3 -> 0f
                t < 3.0e-3 -> 3.3f
                else -> 0f
            }
        }
        val b = C.bounce(v, 0.0, dt, 1.65, 3.3)
        assertEquals(5, b.transitions)
        assertEquals(2e-3, b.durationS, 2 * dt)
        assertEquals(5, C.debounceMs(b.durationS))
        assertEquals(V.WARN, C.bounceResult(b, true).verdict)
    }
}

class ReportTest {
    @Test
    fun linesWithoutAFrame() {
        val s = org.openosc.core.model.ScopeSettings()
        val lines = org.openosc.core.analysis.Report.lines(null, s, listOf(M.FREQ), "2026-12-09 23:00", "ZT703S")
        assertEquals("OpenOSC  ·  ZT703S  ·  2026-12-09 23:00", lines[0])
        assertTrue(lines[1].startsWith("1.00 ms/div"), lines[1])
        assertTrue(lines.any { it.startsWith("CH2 ") && it.contains("V/div DC") }, lines.toString())
    }
}

class HarmonicsTest {
    @Test
    fun thdOfASineWithFivePercentThird() {
        // 1 kHz sine + 5 % third harmonic, 1 MSa/s; 50 periods (honest) and 5 periods (too few).
        fun run(n: Int): org.openosc.core.analysis.HarmonicReport? {
            val dt = 1e-6
            val v = FloatArray(n) { (kotlin.math.sin(2 * Math.PI * 1000 * it * dt) + 0.05 * kotlin.math.sin(2 * Math.PI * 3000 * it * dt)).toFloat() }
            val s = org.openosc.core.dsp.Analysis.spectrum(v, dt, org.openosc.core.dsp.FftWindow.HANN) ?: return null
            return org.openosc.core.analysis.Harmonics.analyze(s)
        }
        if (!org.openosc.core.dsp.Analysis.available) return
        val long = assertNotNullOrFail(run(65536))
        assertEquals(5.0, long.thdPercent, 0.6)
        // About five periods: the bands would overlap, so no THD rather than a wrong one.
        assertEquals(null, run(4096))
    }

    private fun <T> assertNotNullOrFail(v: T?): T = v ?: throw AssertionError("expected a value")
}

class StepFitTest {
    /** A 3.3 V square wave of [period] through an RC of [tau], sampled at [dt]. */
    private fun rc(tau: Double, period: Double, dt: Double, n: Int, noise: Double = 0.0): FloatArray {
        val rnd = kotlin.random.Random(3)
        var v = 0.0
        return FloatArray(n) { i ->
            val t = i * dt
            val drive = if ((t / (period / 2)).toInt() % 2 == 0) 3.3 else 0.0
            v += (drive - v) * (1 - kotlin.math.exp(-dt / tau))
            (v + noise * rnd.nextDouble(-1.0, 1.0)).toFloat()
        }
    }

    @Test
    fun findsTheTimeConstant() {
        // 10 kΩ and 100 nF: τ = 1 ms, a 10 ms square wave settles fully.
        val f = org.openosc.core.analysis.Checks.stepFit(rc(1e-3, 10e-3, 10e-6, 2000, noise = 0.005), 10e-6)!!
        assertEquals(1e-3, f.tau, 0.05e-3)
        assertTrue(f.r2 > 0.98, "r2 ${f.r2}")
        assertTrue(!f.unsettled)
        val r = org.openosc.core.analysis.Checks.stepResult(f, 10_000.0)
        assertEquals(org.openosc.core.analysis.Verdict.GOOD, r.verdict)
        assertTrue(r.lines.any { it.label.startsWith("C =") && Regex("^(9[5-9](\\.\\d)?|10[0-5](\\.\\d)?) nF$").matches(it.value) }, r.lines.toString())
    }

    @Test
    fun flagsAnEdgeThatDoesNotSettle() {
        // τ = 2 ms against a 4 ms period: each half period is only one τ.
        val f = org.openosc.core.analysis.Checks.stepFit(rc(2e-3, 4e-3, 10e-6, 3000), 10e-6)
        assertTrue(f == null || f.unsettled || org.openosc.core.analysis.Checks.stepResult(f, null).verdict != org.openosc.core.analysis.Verdict.GOOD)
    }
}

class DemoStepTest {
    @Test
    fun theDemoRcGivesItsTimeConstant() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val demo = org.openosc.core.demo.DemoInstrument()
        val session = org.openosc.core.scpi.ScpiSession(demo)
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            // 1 kΩ into the demo's 1 µF: τ = 1 ms, driven by a 100 Hz square as the check suggests.
            session.commands(listOf("DEMO:PART CAP,1000", "SOUR:FUNC SQU", "SOUR:FREQ 100", "OUTP ON"))
            engine.autoSetup()
            kotlinx.coroutines.delay(600)
            val seq = engine.frame.value?.seq ?: 0
            val f = kotlinx.coroutines.withTimeout(5000) {
                engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE }
            }!!
            val t = f.trace(1)!!
            val fit = C.stepFit(t.min, t.dt)
            kotlin.test.assertNotNull(fit, "no edge in ${t.count} samples at ${t.dt}")
            assertEquals(1e-3, fit.tau, 0.08e-3)
            val r = C.stepResult(fit, 1000.0)
            assertEquals(V.GOOD, r.verdict, r.lines.toString())
            assertTrue(r.lines.any { it.label.startsWith("C =") && Regex("^9[2-9]\\d nF$|^1\\.0\\d µF$").matches(it.value) }, r.lines.toString())
            assertTrue(minOf(fit.startV, fit.finalV) < 0.1 && maxOf(fit.startV, fit.finalV) > 3.2, "step ${fit.startV} → ${fit.finalV}")
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
