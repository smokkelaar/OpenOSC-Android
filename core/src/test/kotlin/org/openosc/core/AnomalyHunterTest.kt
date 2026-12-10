package org.openosc.core

import org.openosc.core.analysis.AnomalyHunter
import org.openosc.core.analysis.DisplayTrace
import org.openosc.core.dsp.Measurement
import org.openosc.core.dsp.MeasurementSet
import kotlinx.coroutines.cancel
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnomalyHunterTest {
    private val rnd = Random(11)
    private val n = 2000
    private val dt = 1e-6

    /** A 1 kHz, 3.3 Vpp square-ish wave with noise, trigger jitter, and an optional glitch or frequency change. */
    private fun frame(freq: Double = 1000.0, glitchAt: Int? = null, amp: Double = 3.3): Pair<DisplayTrace, MeasurementSet> {
        val jitter = rnd.nextDouble(-0.5, 0.5) * dt
        val v = FloatArray(n) { i ->
            val t = (i - n / 2) * dt + jitter
            val s = sin(2 * PI * freq * t)
            val sq = amp / 2 * kotlin.math.tanh(8 * s) + amp / 2
            (sq + 0.01 * rnd.nextDouble(-1.0, 1.0)).toFloat()
        }
        if (glitchAt != null) for (i in glitchAt until glitchAt + 4) v[i] = (amp - v[i]).toFloat()
        // Measurements as the native code would give them, with a little noise of their own.
        val m = DoubleArray(Measurement.entries.size) { Double.NaN }
        m[Measurement.FREQ.ordinal] = freq * (1 + 0.0005 * rnd.nextDouble(-1.0, 1.0))
        m[Measurement.VPP.ordinal] = v.max() - v.min().toDouble()
        m[Measurement.MAX.ordinal] = v.max().toDouble()
        m[Measurement.MIN.ordinal] = v.min().toDouble()
        m[Measurement.MEAN.ordinal] = v.average()
        m[Measurement.RMS.ordinal] = kotlin.math.sqrt(v.sumOf { it.toDouble() * it } / n)
        m[Measurement.DUTY.ordinal] = 50.0 + 0.1 * rnd.nextDouble(-1.0, 1.0)
        m[Measurement.CYCLES.ordinal] = 2.0
        return DisplayTrace(1, -n / 2 * dt, dt, v, null) to MeasurementSet(m)
    }

    private fun AnomalyHunter.feed(f: Pair<DisplayTrace, MeasurementSet>, seq: Long) = offer(seq, mapOf(1 to f.first), mapOf(1 to f.second))

    @Test
    fun learnsThenStaysQuietOnNormalFrames() {
        val h = AnomalyHunter()
        var seq = 0L
        repeat(24) { assertNull(h.feed(frame(), seq++)) }
        assertTrue(!h.learning)
        var flagged = 0
        repeat(600) { if (h.feed(frame(), seq++) != null) flagged++ }
        assertEquals(0, flagged, "false alarms in 600 normal frames")
    }

    @Test
    fun catchesAGlitchAFrequencyStepAndADroop() {
        val h = AnomalyHunter()
        var seq = 0L
        repeat(60) { h.feed(frame(), seq++) }
        // A 4 µs glitch in the middle of a high level: the shape gives it away.
        val g = h.feed(frame(glitchAt = 1300), seq++)
        assertNotNull(g)
        assertEquals(1, g.channel)
        // A 3 % slower clock.
        val f = h.feed(frame(freq = 970.0), seq++)
        assertNotNull(f)
        assertTrue(f.what == "Freq" || f.what == "shape", f.text)
        // A supply droop: 10 % less amplitude.
        val d = h.feed(frame(amp = 2.97), seq++)
        assertNotNull(d)
        assertTrue(d.text.startsWith("CH1"), d.text)
        // Odd frames were not learned: normal ones still pass.
        assertNull(h.feed(frame(), seq++))
    }

    @Test
    fun relearnsWhenTheTimeBaseChanges() {
        val h = AnomalyHunter()
        var seq = 0L
        repeat(30) { h.feed(frame(), seq++) }
        assertTrue(!h.learning)
        val (t, m) = frame()
        h.offer(seq, mapOf(1 to DisplayTrace(1, t.t0, dt * 2, t.min, null)), mapOf(1 to m))
        assertTrue(h.learning)
    }
}

class AnomalyHunterDemoTest {
    @Test
    fun noFalseAlarmsOnTheDemo() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        val proc = org.openosc.core.analysis.FrameProcessor()
        val h = AnomalyHunter()
        val found = ArrayList<String>()
        try {
            engine.start()
            var last = -1L
            var frames = 0
            kotlinx.coroutines.withTimeout(60_000) {
                engine.frame.collect { f ->
                    if (f == null || f.seq == last || f.kind != org.openosc.core.model.FrameKind.WAVE) return@collect
                    last = f.seq
                    val p = proc.process(f, org.openosc.core.analysis.ProcessingOptions())
                    h.offer(f.seq, p.traces, p.measurements)?.let { found += (if (frames >= 150) "after: " else "") + it.text + " (z %.1f)".format(it.score) }
                    frames++
                    if (frames == 150) engine.command("DEMO:GLITCH 1")
                    if (frames >= 165) throw kotlinx.coroutines.CancellationException("done")
                }
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
        } finally {
            engine.stop()
            scope.cancel()
        }
        println("hunter on the demo: ${h.checked} frames, found $found")
        assertTrue(h.checked >= 150, "checked ${h.checked}")
        assertTrue(found.count { !it.startsWith("after") } <= 1, "false alarms: $found")
        assertTrue(found.any { it.startsWith("after") && it.contains("CH1") }, "missed the demo glitch: $found")
    }
}

class AnomalyHunterPersistTest {
    @Test
    fun aLastingChangeBecomesTheNewNormal() {
        val h = AnomalyHunter()
        fun f(level: Double): Pair<Map<Int, DisplayTrace>, Map<Int, MeasurementSet>> {
            val v = FloatArray(500) { (level + 0.001 * (it % 7)).toFloat() }
            val m = DoubleArray(Measurement.entries.size) { Double.NaN }
            m[Measurement.MEAN.ordinal] = level
            m[Measurement.VPP.ordinal] = 1.0
            return mapOf(1 to DisplayTrace(1, 0.0, 1e-6, v, null)) to mapOf(1 to MeasurementSet(m))
        }
        var seq = 0L
        repeat(30) { val (t, m) = f(1.0); h.offer(seq++, t, m) }
        var hits = 0
        repeat(40) { val (t, m) = f(2.0); if (h.offer(seq++, t, m) != null) hits++ }
        assertEquals(8, hits)
        assertEquals(1, h.relearned)
        assertTrue(!h.learning)
    }
}
