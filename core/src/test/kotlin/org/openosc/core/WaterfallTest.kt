package org.openosc.core

import org.openosc.core.analysis.Waterfall
import org.openosc.core.dsp.Spectrum
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WaterfallTest {
    private fun spectrum(peakHz: Double, bins: Int = 4097, binHz: Double = 100.0): Spectrum {
        val db = FloatArray(bins) { -100f }
        val b = (peakHz / binHz).toInt()
        db[b] = -10f
        return Spectrum(db, bins, binHz, peakHz, -10.0)
    }

    @Test
    fun rowsFollowTheTonesNewestFirst() {
        val w = Waterfall(columns = 400)
        w.add(spectrum(50_000.0), log = false)
        w.add(spectrum(100_000.0), log = false)
        assertEquals(2, w.size)
        val newest = w.row(0)
        val col = newest.indices.maxBy { newest[it] }
        // 100 kHz of 409.6 kHz on a linear axis: column ≈ 97.
        assertTrue(kotlin.math.abs(w.freqAt(col + 0.5) - 100_000.0) < 1500, "col $col → ${w.freqAt(col + 0.5)}")
        assertEquals(-10f, w.peakDb())
        // A new bin spacing starts again.
        w.add(spectrum(1000.0, binHz = 10.0), log = true)
        assertEquals(1, w.size)
        val r = w.row(0)
        val c = r.indices.maxBy { r[it] }
        assertTrue(kotlin.math.abs(w.freqAt(c + 0.5) / 1000.0 - 1) < 0.05, "log col $c → ${w.freqAt(c + 0.5)}")
    }

    @Test
    fun keepsAtMostMaxRows() {
        val w = Waterfall(columns = 64, maxRows = 10)
        repeat(25) { w.add(spectrum(10_000.0 + it * 1000), log = true) }
        assertEquals(10, w.size)
    }
}
