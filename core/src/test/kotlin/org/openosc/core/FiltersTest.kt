package org.openosc.core

import org.openosc.core.dsp.Filters
import org.openosc.core.dsp.MathOperation
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FiltersTest {
    private val dt = 1e-5

    private fun tone(f: Double, n: Int = 20000) = FloatArray(n) { (sin(2 * PI * f * it * dt)).toFloat() }

    /** RMS over the middle half, away from the ends. */
    private fun rms(x: FloatArray): Double {
        val a = x.size / 4
        val b = 3 * x.size / 4
        return sqrt((a until b).sumOf { x[it].toDouble() * x[it] } / (b - a))
    }

    @Test
    fun lowPassPassesAndStops() {
        val pass = Filters.zeroPhase(tone(100.0), dt, 1000.0, MathOperation.LOWPASS)!!
        assertEquals(1 / sqrt(2.0), rms(pass), 0.01)
        // At the corner two passes of a 2nd-order Butterworth give −6 dB.
        val corner = Filters.zeroPhase(tone(1000.0), dt, 1000.0, MathOperation.LOWPASS)!!
        assertEquals(0.5 / sqrt(2.0), rms(corner), 0.02)
        val stop = Filters.zeroPhase(tone(10000.0), dt, 1000.0, MathOperation.LOWPASS)!!
        assertTrue(rms(stop) < 0.001, "${rms(stop)}")
    }

    @Test
    fun zeroPhaseKeepsTheEdge() {
        // A step at the middle: the filtered step crosses half way at the same sample.
        val x = FloatArray(4000) { if (it < 2000) 0f else 1f }
        val y = Filters.zeroPhase(x, dt, 2000.0, MathOperation.LOWPASS)!!
        val cross = (1 until y.size).first { y[it - 1] < 0.5f && y[it] >= 0.5f }
        assertTrue(abs(cross - 2000) <= 1, "$cross")
        // No start-up step from a non-zero start.
        val dc = Filters.zeroPhase(FloatArray(1000) { 2.5f }, dt, 100.0, MathOperation.LOWPASS)!!
        assertEquals(2.5, dc.first().toDouble(), 1e-6)
        assertEquals(2.5, dc.last().toDouble(), 1e-6)
    }

    @Test
    fun notchRemovesHumAndHighPassTheOffset() {
        val x = FloatArray(40000) { i -> (0.3 * sin(2 * PI * 50 * i * dt) + 0.1 * sin(2 * PI * 1000 * i * dt) + 2.0).toFloat() }
        val n = Filters.zeroPhase(x, dt, 50.0, MathOperation.NOTCH)!!
        // 2 V of DC and the 1 kHz tone stay, the 50 Hz goes.
        val ac = FloatArray(n.size) { n[it] - 2f }
        assertEquals(0.1 / sqrt(2.0), rms(ac), 0.01)
        val h = Filters.zeroPhase(x, dt, 500.0, MathOperation.HIGHPASS)!!
        assertEquals(0.1 / sqrt(2.0), rms(h), 0.01)
        assertNull(Filters.zeroPhase(x, dt, 60000.0, MathOperation.LOWPASS))
    }

    @Test
    fun aChannelsOwnFilterReachesTheMathAndLeavesTheOtherAlone() {
        fun trace(ch: Int, v: FloatArray) = org.openosc.core.model.Trace(ch, org.openosc.core.model.Preamble(0, 0, v.size, 1, dt, 0.0, 0.0, 1.0, 0.0, 0.0), v, null)
        val hum = FloatArray(20000) { i -> (sin(2 * PI * 100 * i * dt) + 0.5 * sin(2 * PI * 10000 * i * dt)).toFloat() }
        val frame = org.openosc.core.model.Frame(1, listOf(trace(1, hum), trace(2, hum)))
        val o = org.openosc.core.analysis.ProcessingOptions(
            measure = false, math = MathOperation.SUB,
            channelFilters = mapOf(1 to org.openosc.core.analysis.ChannelFilter(MathOperation.LOWPASS, 1000.0)),
        )
        val p = org.openosc.core.analysis.FrameProcessor().process(frame, o)
        assertEquals(1 / sqrt(2.0), rms(p.traces[1]!!.min), 0.01)
        assertEquals(sqrt(0.5 + 0.125), rms(p.traces[2]!!.min), 0.01)
        // CH1 − CH2 is what the filter took out.
        assertEquals(0.5 / sqrt(2.0), rms(p.traces[org.openosc.core.analysis.MATH_CHANNEL]!!.min), 0.01)
    }

    @Test
    fun measurementsOfAFilteredTraceLeaveOutItsEnds() {
        // Five periods of a sine at the corner, starting anywhere: the two passes halve it.
        for (step in 0 until 16) {
            val x = FloatArray(5000) { i -> sin(2 * PI * (i / 1000.0 + step / 16.0)).toFloat() }
            val y = Filters.zeroPhase(x, 1e-6, 1000.0, MathOperation.LOWPASS)!!
            assertTrue(y.max() < 1f && y.min() > -1f, "never beyond the signal itself: phase $step/16, ${y.min()}..${y.max()}")
            val pre = org.openosc.core.model.Preamble(0, 0, x.size, 1, 1e-6, 0.0, 0.0, 1.0, 0.0, 0.0)
            val p = org.openosc.core.analysis.FrameProcessor().process(
                org.openosc.core.model.Frame(1, listOf(org.openosc.core.model.Trace(1, pre, x, null))),
                org.openosc.core.analysis.ProcessingOptions(channelFilters = mapOf(1 to org.openosc.core.analysis.ChannelFilter(MathOperation.LOWPASS, 1000.0))),
            )
            assertEquals(1.0, p.measurements[1]!![org.openosc.core.dsp.Measurement.VPP]!!, 0.02, "phase $step/16")
            assertEquals(5000, p.traces[1]!!.count)
        }
    }
}
