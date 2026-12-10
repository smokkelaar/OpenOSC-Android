package org.openosc.core

import org.openosc.core.analysis.FrameProcessor
import org.openosc.core.analysis.ProcessingOptions
import org.openosc.core.model.Frame
import org.openosc.core.model.Preamble
import org.openosc.core.model.Trace
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpectrumAverageTest {
    private val rnd = Random(3)

    private fun frame(seq: Long, burst: Boolean): Frame {
        val n = 4096
        val dt = 1e-5
        // A 1 kHz tone in noise; every few frames a 7 kHz burst.
        val v = FloatArray(n) { i ->
            val t = i * dt
            (0.5 * sin(2 * PI * 1000 * t) + (if (burst) 0.2 * sin(2 * PI * 7000 * t) else 0.0) + 0.05 * rnd.nextDouble(-1.0, 1.0)).toFloat()
        }
        val pre = Preamble(0, 0, n, 1, dt, 0.0, 0.0, 0.01, 0.0, 128.0)
        return Frame(seq, listOf(Trace(1, pre, v, null)))
    }

    @Test
    fun averageSmoothsAndHoldKeepsTheBurst() {
        if (!org.openosc.core.dsp.NativeDsp.available) return
        val proc = FrameProcessor()
        val plain = proc.process(frame(1, false), ProcessingOptions(fftChannel = 1)).spectrum
        assertNotNull(plain)
        assertNull(plain.hold)
        val o = ProcessingOptions(fftChannel = 1, fftAverage = 16, fftMaxHold = true)
        var last = plain
        for (k in 0 until 20) last = proc.process(frame(2L + k, k == 5), o).spectrum!!
        assertEquals(16, last.averaged)
        assertEquals(1000.0, last.peakHz, last.binHz)
        val hold = assertNotNull(last.hold)
        val b7 = (7000 / last.binHz).toInt()
        val holdAt7 = (b7 - 2..b7 + 2).maxOf { hold[it] }
        val avgAt7 = (b7 - 2..b7 + 2).maxOf { last.dbv[it] }
        // The burst stays in the hold, well above where the average has let it fade.
        // 0.2 V peak is −17 dBV; between bins it reads a little lower.
        assertEquals(-17.0, holdAt7.toDouble(), 2.0)
        assertTrue(holdAt7 > avgAt7 + 6, "hold $holdAt7 avg $avgAt7")
        // The noise floor of the average varies less than a single frame's.
        fun spread(a: FloatArray, from: Int, to: Int): Double {
            val s = (from until to).map { a[it].toDouble() }
            val m = s.average()
            return kotlin.math.sqrt(s.sumOf { (it - m) * (it - m) } / s.size)
        }
        val lo = (12000 / last.binHz).toInt()
        val hi = (20000 / last.binHz).toInt()
        assertTrue(spread(last.dbv, lo, hi) < 0.6 * spread(plain.dbv, lo, hi), "${spread(last.dbv, lo, hi)} vs ${spread(plain.dbv, lo, hi)}")
    }
}
