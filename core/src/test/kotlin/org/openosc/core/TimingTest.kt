package org.openosc.core

import org.openosc.core.analysis.Timing
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimingTest {
    private val rnd = Random(5)
    private val dt = 10e-9

    /** 64K samples, 8-bit steps at 1 V/div and a little noise. */
    private fun capture(n: Int = 65536, f: (Double) -> Double): FloatArray {
        val lsb = 3.0 / 80
        val t0 = rnd.nextDouble() * 1e-6
        return FloatArray(n) { i ->
            val v = f(t0 + i * dt) + 0.01 * rnd.nextDouble(-1.0, 1.0)
            (Math.round(v / lsb) * lsb).toFloat()
        }
    }

    @Test
    fun spreadSpectrum() {
        val r = assertNotNull(Timing.analyze(capture { Timing.demoClock("SSC", it) }, 0.0, dt))
        assertEquals(997.5e3, r.frequency, 500.0)
        val m = assertNotNull(r.main, r.summary)
        assertEquals(31.5e3, m.frequency, 1e3)
        assertEquals(0.5, r.deviationPct, 0.1)
        assertTrue(r.summary.startsWith("Spread-spectrum clock"), r.summary)
    }

    @Test
    fun periodicJitter() {
        val r = assertNotNull(Timing.analyze(capture { Timing.demoClock("PJ", it) }, 0.0, dt))
        assertEquals(1e6, r.frequency, 50.0)
        assertTrue(r.frequencySigma > 0 && r.frequencySigma < 50.0, "${r.frequencySigma}")
        val m = assertNotNull(r.main, r.summary)
        assertEquals(200e3, m.frequency, 2e3)
        assertEquals(5e-9, m.amplitude, 1e-9)
        assertTrue(r.summary.startsWith("Periodic jitter at 200 kHz"), r.summary)
    }

    @Test
    fun cleanAndRandom() {
        val clean = assertNotNull(Timing.analyze(capture { Timing.demoClock("CLEAN", it) }, 0.0, dt))
        assertNull(clean.main, clean.summary)
        assertTrue(clean.summary.startsWith("Clean clock"), "${clean.summary} ${clean.tieRms} ${clean.floor}")
        // 3 ns rms of random jitter on each edge.
        val g = Random(11)
        val offsets = DoubleArray(1000) { 0.003 * g.nextDouble(-1.0, 1.0) * 1.732 }
        val random = assertNotNull(
            Timing.analyze(
                capture { t ->
                    val c = floor(t * 1e6).toInt()
                    var x = t * 1e6 - c - offsets[c]
                    if (x < 0) x += 1.0
                    3.3 * when {
                        x < 0.02 -> x / 0.02
                        x < 0.5 -> 1.0
                        x < 0.52 -> 1 - (x - 0.5) / 0.02
                        else -> 0.0
                    }
                },
                0.0, dt,
            ),
        )
        assertNull(random.main, random.summary)
        assertEquals(3e-9, random.tieRms, 0.6e-9)
        assertEquals(3e-9 * 1.414, random.periodRms, 0.8e-9)
        assertTrue(random.summary.startsWith("Random jitter"), random.summary)
    }

    @Test
    fun sineAndTooFewEdges() {
        val r = assertNotNull(Timing.analyze(capture { sin(2 * PI * 123.4e3 * it) }, 0.0, dt))
        assertEquals(123.4e3, r.frequency, 5.0)
        assertNull(Timing.analyze(capture(2000) { sin(2 * PI * 1e5 * it) }, 0.0, dt))
        assertNull(Timing.analyze(capture { 1.0 }, 0.0, dt))
    }
}

class TimingDemoTest {
    @Test
    fun theDemoClocks() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            engine.setChannelScale(1, 1.0)
            engine.setChannelOffset(1, -1.5)
            engine.setTimeScale(10e-6)
            engine.setTriggerSource(1)
            engine.setTriggerLevel(1.65)
            for ((clock, start) in listOf("SSC" to "Spread-spectrum clock", "PJ" to "Periodic jitter at 200 kHz", "CLEAN" to "Clean clock")) {
                engine.command("DEMO:CLOCK $clock")
                kotlinx.coroutines.delay(400)
                val seq = engine.frame.value?.seq ?: 0
                engine.single()
                // Stopped: the whole raw record is fetched, as the app shows it.
                val f = kotlinx.coroutines.withTimeout(15000) { engine.record.first { it != null && it.seq > seq } }!!
                val t = f.trace(1)!!
                val r = assertNotNull(Timing.analyze(t.min, t.t0, t.dt), "$clock ${t.count} at ${t.dt}")
                assertTrue(r.summary.startsWith(start), "$clock ${t.count} at ${t.dt}: ${r.summary} tie ${r.tieRms} floor ${r.floor}")
                engine.run()
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}

class TimebaseCalibrationTest {
    @Test
    fun aCorrectionScalesEveryInterval() {
        val pre = org.openosc.core.model.Preamble(0, 0, 4000, 1, 9.7e-9, 0.0, 0.0, 1.0, 0.0, 0.0)
        val g = Random(2)
        val v = FloatArray(4000) { (Timing.demoClock("CLEAN", it * 9.7e-9) + 0.01 * g.nextDouble(-1.0, 1.0)).toFloat() }
        val frame = org.openosc.core.model.Frame(1, listOf(org.openosc.core.model.Trace(1, pre, v, null)))
        val proc = org.openosc.core.analysis.FrameProcessor()
        val plain = proc.process(frame, org.openosc.core.analysis.ProcessingOptions(measure = false)).traces[1]!!
        // A meter whose crystal runs 50 ppm slow reads 1 MHz as 1.00005 MHz; the correction undoes it.
        val fixed = proc.process(frame, org.openosc.core.analysis.ProcessingOptions(measure = false, timebasePpm = -50.0)).traces[1]!!
        assertEquals(plain.dt * (1 - 50e-6), fixed.dt, 1e-18)
        val f1 = Timing.analyze(plain.samples(), plain.t0, plain.dt)!!.frequency
        val f2 = Timing.analyze(fixed.samples(), fixed.t0, fixed.dt)!!.frequency
        assertEquals(50.0, (f2 / f1 - 1) * 1e6, 0.01)
    }
}
