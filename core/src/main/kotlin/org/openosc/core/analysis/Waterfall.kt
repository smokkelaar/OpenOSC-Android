package org.openosc.core.analysis

import org.openosc.core.dsp.Spectrum
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The spectrum over time: each frame's spectrum becomes one row of [columns] values (the
 * highest dBV in each column's frequency span, on a log or linear axis like the spectrum
 * plot), newest first. A change of bin spacing or axis starts it afresh.
 */
class Waterfall(val columns: Int = 512, val maxRows: Int = 160) {
    private val rows = ArrayDeque<FloatArray>()
    private var key: Triple<Double, Int, Boolean>? = null

    /** The frequency span of the rows: lowest and highest frequency, and the axis. */
    var fMin = 0.0
        private set
    var fMax = 0.0
        private set
    var logAxis = true
        private set

    /** Bumped on every change, so a view knows when to redraw. */
    var version = 0L
        private set

    val size: Int get() = rows.size

    fun clear() {
        rows.clear()
        key = null
        version++
    }

    fun add(s: Spectrum, log: Boolean) {
        if (s.bins < 4) return
        val k = Triple(s.binHz, s.bins, log)
        if (k != key) {
            rows.clear()
            key = k
            logAxis = log
            fMax = s.binHz * (s.bins - 1)
            fMin = if (log) max(s.binHz, fMax / 1e5) else 0.0
        }
        val row = FloatArray(columns) { -200f }
        var bin = 1
        for (col in 0 until columns) {
            val fEnd = if (log) 10.0.pow(log10(fMin) + (col + 1).toDouble() / columns * (log10(fMax) - log10(fMin))) else fMax * (col + 1) / columns
            val endBin = min(s.bins - 1, (fEnd / s.binHz).toInt())
            if (endBin < bin) {
                // Narrower than a bin: repeat the bin this column falls in.
                row[col] = s.dbv[min(bin, s.bins - 1)]
                continue
            }
            var m = -200f
            for (b in bin..endBin) m = max(m, s.dbv[b])
            row[col] = m
            bin = endBin + 1
        }
        rows.addFirst(row)
        while (rows.size > maxRows) rows.removeLast()
        version++
    }

    /** Row [i], 0 = newest. */
    fun row(i: Int): FloatArray = rows[i]

    /** The highest level in the rows, for the colour scale. */
    fun peakDb(): Float {
        var m = -200f
        for (r in rows) for (v in r) if (v > m) m = v
        return m
    }

    /** The frequency at the left edge of column [col]. */
    fun freqAt(col: Double): Double = if (logAxis) 10.0.pow(log10(fMin) + col / columns * (log10(fMax) - log10(fMin))) else fMax * col / columns
}
