package org.openosc.core

import org.openosc.core.analysis.CarChecks
import org.openosc.core.analysis.Verdict
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CarChecksTest {
    private val rnd = Random(5)

    /** Bridge-rectified three-phase output, [fe] electrical Hz, scaled to [pp] volts of ripple; [openDiode] drops phase A's + diode. */
    private fun alternator(mean: Double, pp: Double, fe: Double, dt: Double, n: Int, openDiode: Boolean = false, noise: Double = 0.02): FloatArray {
        val raw = DoubleArray(n) { i ->
            val t = i * dt
            val a = sin(2 * PI * fe * t)
            val b = sin(2 * PI * fe * t - 2 * PI / 3)
            val c = sin(2 * PI * fe * t + 2 * PI / 3)
            val hi = if (openDiode) max(b, c) else max(a, max(b, c))
            hi - min(a, min(b, c))
        }
        val lo = raw.min()
        val span = raw.max() - lo
        val healthySpan = 2 - kotlin.math.sqrt(3.0) // ripple of a healthy bridge, in the same units
        val k = pp / (if (openDiode) healthySpan else span)
        val m = raw.average()
        return FloatArray(n) { (mean + (raw[it] - m) * k + noise * rnd.nextDouble(-1.0, 1.0)).toFloat() }
    }

    @Test
    fun restVoltageGivesStateOfCharge() {
        val v = FloatArray(4000) { (12.45 + 0.01 * rnd.nextDouble(-1.0, 1.0)).toFloat() }
        val r = CarChecks.charging(v, 1e-4)
        assertEquals(Verdict.GOOD, r.verdict, r.toString())
        assertTrue(r.lines.any { it.label.startsWith("State of charge") && it.value in listOf("75 %", "76 %", "77 %") }, r.lines.toString())
        assertEquals(Verdict.BAD, CarChecks.charging(FloatArray(4000) { 11.9f }, 1e-4).verdict)
    }

    @Test
    fun healthyAlternator() {
        // 14.2 V, 0.15 V ripple, 200 Hz electrical (1.2 kHz ripple), 2 ms/div-like capture.
        val r = CarChecks.charging(alternator(14.2, 0.15, 200.0, 2e-6, 12000), 2e-6)
        assertEquals(Verdict.GOOD, r.verdict, r.toString())
        assertTrue(r.lines.any { it.label == "Ripple frequency" && it.value.startsWith("1.2") }, r.lines.toString())
    }

    @Test
    fun coarseStepsDoNotLookLikeAFault() {
        // At 2 V/div one ADC step is 75 mV: a healthy 0.15 V ripple is two or three steps.
        val v = alternator(14.2, 0.15, 200.0, 2e-6, 12000, noise = 0.04).map { (Math.round(it / 0.075) * 0.075).toFloat() }.toFloatArray()
        val r = CarChecks.charging(v, 2e-6)
        assertTrue(!r.summary.contains("diode"), r.toString())
    }

    @Test
    fun openDiodeShowsInTheHumps() {
        val r = CarChecks.charging(alternator(13.9, 0.15, 200.0, 2e-6, 12000, openDiode = true), 2e-6)
        assertEquals(Verdict.BAD, r.verdict, r.toString())
        assertTrue(r.summary.contains("diode"), r.summary)
        // Also at 2 V/div with 75 mV steps.
        val q = alternator(13.9, 0.15, 200.0, 2e-6, 12000, openDiode = true, noise = 0.04).map { (Math.round(it / 0.075) * 0.075).toFloat() }.toFloatArray()
        assertTrue(CarChecks.charging(q, 2e-6).summary.contains("diode"), CarChecks.charging(q, 2e-6).toString())
    }

    @Test
    fun overchargingIsFlagged() {
        val r = CarChecks.charging(alternator(15.3, 0.1, 200.0, 2e-6, 12000), 2e-6)
        assertEquals(Verdict.BAD, r.verdict, r.toString())
        assertTrue(r.summary.contains("regulator"), r.summary)
    }

    /** A start: rest, an inrush dip, compression dips (one weaker cylinder), then the engine runs. */
    private fun start(cyl: Int, rpm: Double, weak: Int?, weakShare: Double, dt: Double, seconds: Double = 2.4, startAt: Double = 0.24, crank: Double = 1.5): FloatArray {
        val n = (seconds / dt).toInt()
        val f = rpm / 60 * cyl / 2
        return FloatArray(n) { i ->
            val t = i * dt
            val v = when {
                t < startAt -> 12.6
                t < startAt + crank -> {
                    val tc = t - startAt
                    val inrush = 0.6 * kotlin.math.exp(-tc / 0.04)
                    val k = (tc * f).toInt()
                    val phase = tc * f - k
                    val depth = if (weak != null && k % cyl == weak) 0.6 * (1 - weakShare) else 0.6
                    // A dip per compression: a raised cosine over 60 % of the interval.
                    val dip = if (phase < 0.6) depth * (1 - kotlin.math.cos(2 * PI * phase / 0.6)) / 2 else 0.0
                    10.6 - inrush - dip
                }
                else -> 14.2 - 1.5 * kotlin.math.exp(-(t - startAt - crank) / 0.2)
            }
            (v + 0.02 * rnd.nextDouble(-1.0, 1.0)).toFloat()
        }
    }

    @Test
    fun evenCompressionAndAGoodStart() {
        val r = CarChecks.cranking(start(4, 200.0, null, 0.0, 1.5e-4), 1.5e-4, 4)
        assertEquals(Verdict.GOOD, r.verdict, r.toString())
        assertTrue(r.lines.any { it.label == "Cranking speed" && it.value.removeSuffix(" rpm").toInt() in 185..215 }, r.lines.toString())
        assertTrue(r.lines.any { it.label == "After the start" }, r.lines.toString())
    }

    @Test
    fun findsTheWeakCylinder() {
        val r = CarChecks.cranking(start(4, 200.0, 2, 0.4, 1.5e-4), 1.5e-4, 4)
        assertEquals(Verdict.BAD, r.verdict, r.toString())
        assertTrue(r.summary.contains("one cylinder in 4", ignoreCase = true), r.summary)
    }

    @Test
    fun deepDipMeansAWeakBattery() {
        val v = start(4, 200.0, null, 0.0, 1.5e-4).map { if (it < 12f) it - 1.2f else it }.toFloatArray()
        val r = CarChecks.cranking(v, 1.5e-4, null)
        assertTrue(r.verdict == Verdict.BAD || r.verdict == Verdict.WARN, r.toString())
        assertTrue(r.summary.contains("weak battery"), r.summary)
    }
}

class CarDemoTest {
    private fun capture(mode: String, single: Boolean): Pair<FloatArray, Double> = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            engine.command("DEMO:CAR $mode")
            engine.setChannelScale(1, 2.0)
            engine.setChannelOffset(1, -8.0)
            engine.setTimeScale(if (single) 0.2 else 2e-3)
            engine.setTriggerSource(1)
            engine.setTriggerSlope(!single)
            engine.setTriggerLevel(if (single) 11.0 else 13.0)
            engine.setTriggerPosition(if (single) 10.0 else 50.0)
            if (single) engine.setRoll(false)
            kotlinx.coroutines.delay(600)
            val seq = engine.frame.value?.seq ?: 0
            if (single) engine.single() else kotlinx.coroutines.delay(400)
            val f = kotlinx.coroutines.withTimeout(15000) { engine.frame.first { it != null && it.seq > seq && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
            val t = f.trace(1)!!
            t.min to t.dt
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    @Test
    fun theDemoCarChecksWork() {
        val (run, dtRun) = capture("RUN", false)
        val good = CarChecks.charging(run, dtRun)
        assertEquals(Verdict.GOOD, good.verdict, good.toString())
        val (bad, dtBad) = capture("DIODE", false)
        val diode = CarChecks.charging(bad, dtBad)
        assertTrue(diode.summary.contains("diode"), diode.toString())
        val (crank, dtCrank) = capture("CRANK", true)
        val c = CarChecks.cranking(crank, dtCrank, 4)
        assertTrue(c.summary.contains("one cylinder in 4", ignoreCase = true), "${crank.size} samples at $dtCrank: $c")
    }
}
