package org.openosc.core

import org.junit.Assume.assumeTrue
import org.openosc.core.dsp.Analysis
import org.openosc.core.dsp.DecodedKind
import org.openosc.core.dsp.FftWindow
import org.openosc.core.dsp.MathOperation
import org.openosc.core.dsp.Measurement
import org.openosc.core.dsp.NativeDsp
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Runs against the host build of the native library (cmake -S dsp -B dsp/build-host). */
class NativeDspTest {
    @BeforeTest
    fun needsLibrary() {
        assumeTrue("native DSP library not built for the host", NativeDsp.available)
    }

    @Test
    fun spectrumFindsTheTone() {
        val fs = 1e6
        val x = FloatArray(8192) { (0.5 * sin(2 * PI * 12_345.0 * it / fs)).toFloat() }
        val s = assertNotNull(Analysis.spectrum(x, 1 / fs, FftWindow.FLATTOP))
        assertEquals(12_345.0, s.peakHz, s.binHz / 2)
        assertEquals(20 * kotlin.math.log10(0.5 / kotlin.math.sqrt(2.0)), s.peakDbv, 0.2)
    }

    @Test
    fun measuresAndComputes() {
        val fs = 1e6
        val x = FloatArray(10_000) { if ((it / 250) % 4 == 0) 3.3f else 0f } // 1 kHz, 25 % duty
        val m = assertNotNull(Analysis.measure(x, 1 / fs))
        assertEquals(1000.0, m[Measurement.FREQ]!!, 1.0)
        assertEquals(25.0, m[Measurement.DUTY]!!, 0.5)
        val sum = assertNotNull(Analysis.math(x, x, 1 / fs, MathOperation.ADD))
        assertEquals(6.6f, sum[0], 1e-6f)
        val up = assertNotNull(Analysis.resample(floatArrayOf(0f, 1f, 0f, -1f, 0f), 0.0, 1.0, 0.0, 0.5, 9, sinc = false))
        assertEquals(0.5f, up[1], 1e-6f)
    }

    @Test
    fun decodesUart() {
        val baud = 9600.0
        val spb = 20
        val bits = mutableListOf<Float>()
        repeat(40) { bits += 3.3f }
        for (c in "OK") {
            val frame = listOf(0) + (0 until 8).map { (c.code shr it) and 1 } + listOf(1, 1)
            for (b in frame) repeat(spb) { bits += if (b == 1) 3.3f else 0f }
        }
        repeat(40) { bits += 3.3f }
        val ev = assertNotNull(Analysis.decodeUart(bits.toFloatArray(), 0.0, 1 / (baud * spb), 1.65f, baud))
        assertEquals(listOf('O'.code, 'K'.code), ev.filter { it.kind == DecodedKind.DATA }.map { it.value })
    }
}
