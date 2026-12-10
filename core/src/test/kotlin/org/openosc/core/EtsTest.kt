package org.openosc.core

import org.openosc.core.analysis.DisplayTrace
import org.openosc.core.analysis.EtsAccumulator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EtsTest {
    private val dt = 1e-8 // 100 MSa/s
    private val f = 21e6 // under five samples per period
    private val n = 64

    /** One frame aligned on the sample nearest the trigger; the true crossing sits at [tau]. */
    private fun frame(tau: Double, ch2Gain: Double = 0.5): Map<Int, DisplayTrace> {
        val t0 = -n / 2 * dt
        val a = FloatArray(n) { sin(2 * PI * f * (t0 + it * dt - tau)).toFloat() }
        val b = FloatArray(n) { (ch2Gain * sin(2 * PI * f * (t0 + it * dt - tau) - PI / 4)).toFloat() }
        return mapOf(1 to DisplayTrace(1, t0, dt, a, null), 2 to DisplayTrace(2, t0, dt, b, null))
    }

    @Test
    fun crossingIsFoundBetweenSamples() {
        for (tau in listOf(-0.4e-8, -0.1e-8, 0.0, 0.23e-8, 0.45e-8)) {
            val tr = frame(tau)[1]!!
            val tc = EtsAccumulator.crossing(tr.min, tr.t0, tr.dt, 0f)
            assertNotNull(tc)
            assertEquals(tau, tc, dt / 25, "tau $tau")
        }
    }

    @Test
    fun rebuildsAnUndersampledSine() {
        val ets = EtsAccumulator(8)
        val rnd = Random(7)
        repeat(160) { ets.add(frame(rnd.nextDouble(-0.5, 0.5) * dt), 1) }
        assertTrue(ets.coverage() > 0.95, "coverage ${ets.coverage()}")
        val out = ets.result()!!
        val a = out[1]!!
        val b = out[2]!!
        assertEquals(dt / 8, a.dt, 1e-20)
        assertEquals((n - 1) * 8 + 1, a.count)
        // Away from the frame edges the rebuilt trace follows the true waveform closely.
        var err = 0.0
        var errB = 0.0
        for (i in a.count / 4 until 3 * a.count / 4) {
            val t = a.t0 + i * a.dt
            err = maxOf(err, abs(a.min[i] - sin(2 * PI * f * t)))
            errB = maxOf(errB, abs(b.min[i] - 0.5 * sin(2 * PI * f * t - PI / 4)))
        }
        assertTrue(err < 0.08, "ch1 error $err")
        assertTrue(errB < 0.05, "ch2 error $errB")
    }

    @Test
    fun startsAgainWhenTheFrameChanges() {
        val ets = EtsAccumulator(4)
        repeat(10) { ets.add(frame(0.1e-8 * it), 1) }
        assertEquals(10, ets.frames)
        val t0 = -n / 2 * dt
        val other = mapOf(1 to DisplayTrace(1, t0, dt * 2, FloatArray(n) { sin(it.toDouble()).toFloat() }, null))
        ets.add(other, 1)
        assertTrue(ets.frames <= 1)
    }
}
