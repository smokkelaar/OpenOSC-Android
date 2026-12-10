package org.openosc.core.analysis

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/** A folded two-bit-wide density plot of a digital signal, with its opening. */
class Eye(
    val width: Int,
    val height: Int,
    /** Hits per cell, row 0 at the top (vMax). */
    val hits: IntArray,
    val vMin: Double,
    val vMax: Double,
    val bitRate: Double,
    val edges: Int,
    /** Edge timing spread against the recovered clock, seconds. */
    val jitterRms: Double,
    val jitterPp: Double,
    /** Worst-case vertical opening at the bit centre, volts (≤ 0 when closed). */
    val eyeHeight: Double,
    /** Horizontal opening: one bit minus the peak-to-peak jitter, seconds. */
    val eyeWidth: Double,
    val threshold: Double,
) {
    val maxHits: Int = hits.maxOrNull() ?: 0
}

/**
 * Eye diagram on the phone: the record is cut into two-bit slices on a clock recovered from
 * the edges and stacked, so noise, slow edges and jitter show at a glance. The bit rate comes
 * from the user, the UART decoder, or the shortest pulse in the record.
 */
object EyeDiagram {
    /** Mid-level crossings (with hysteresis) in seconds from the first sample. */
    fun edges(v: FloatArray, dt: Double, threshold: Double, hysteresis: Double): DoubleArray {
        val out = ArrayList<Double>()
        var state: Boolean? = null
        for (k in 1 until v.size) {
            val x = v[k]
            val next = when {
                x > threshold + hysteresis -> true
                x < threshold - hysteresis -> false
                else -> state
            }
            if (state != null && next != null && next != state) {
                // Interpolate the crossing of the threshold itself, searching back to it.
                var j = k
                while (j > 0 && (v[j] - threshold) * (v[j - 1] - threshold) > 0) j--
                val a = v[(j - 1).coerceAtLeast(0)]
                val b = v[j]
                val f = if (b != a) ((threshold - a) / (b - a)).coerceIn(0.0, 1.0) else 0.5
                out += ((j - 1).coerceAtLeast(0) + f) * dt
            }
            if (next != null) state = next
        }
        return out.toDoubleArray()
    }

    /** The bit period guessed from the edge spacing: the low end of the interval spread. */
    fun estimatePeriod(edges: DoubleArray): Double? {
        if (edges.size < 4) return null
        val gaps = DoubleArray(edges.size - 1) { edges[it + 1] - edges[it] }.filter { it > 0 }.sorted()
        if (gaps.isEmpty()) return null
        // The 10th percentile resists a few glitches; snap the median of the short gaps.
        val p10 = gaps[(gaps.size * 0.1).toInt().coerceAtMost(gaps.size - 1)]
        val short = gaps.filter { it < p10 * 1.5 }
        return short.average()
    }

    fun build(
        v: FloatArray,
        dt: Double,
        bitRate: Double?,
        width: Int = 160,
        height: Int = 100,
    ): Eye? {
        if (v.size < 64 || dt <= 0) return null
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (x in v) {
            if (x < lo) lo = x
            if (x > hi) hi = x
        }
        val span = (hi - lo).toDouble()
        if (span <= 0) return null
        val threshold = (lo + hi) / 2.0
        val e = edges(v, dt, threshold, span * 0.1)
        val period = bitRate?.takeIf { it > 0 }?.let { 1 / it } ?: estimatePeriod(e) ?: return null
        if (period < 2 * dt || e.size < 2) return null

        // Clock phase: circular mean of the edge times modulo one bit.
        var cs = 0.0
        var sn = 0.0
        for (t in e) {
            val a = 2 * PI * (t / period)
            cs += cos(a)
            sn += sin(a)
        }
        val phase = atan2(sn, cs) / (2 * PI) * period
        // Jitter: each edge's distance to the nearest ideal crossing.
        var sum2 = 0.0
        var jMin = Double.MAX_VALUE
        var jMax = -Double.MAX_VALUE
        for (t in e) {
            var d = (t - phase) / period
            d -= floor(d + 0.5)
            val s = d * period
            sum2 += s * s
            if (s < jMin) jMin = s
            if (s > jMax) jMax = s
        }
        val jRms = sqrt(sum2 / e.size)
        val jPp = jMax - jMin

        // Fold: crossings at 0.5 and 1.5 bits, the eye centred at 1 bit.
        val vMin = lo - span * 0.1
        val vMax = hi + span * 0.1
        val hits = IntArray(width * height)
        var highMin = Double.MAX_VALUE
        var lowMax = -Double.MAX_VALUE
        for (k in v.indices) {
            val t = k * dt
            var x = ((t - phase) / period + 0.5) / 2
            x -= floor(x)
            val col = (x * width).toInt().coerceIn(0, width - 1)
            val row = ((vMax - v[k]) / (vMax - vMin) * height).toInt().coerceIn(0, height - 1)
            hits[row * width + col]++
            // Bit centre: within ±5 % of a bit around 1.0 bit (x = 0.5).
            if (kotlin.math.abs(x - 0.5) < 0.025) {
                val y = v[k].toDouble()
                if (y >= threshold) {
                    if (y < highMin) highMin = y
                } else if (y > lowMax) {
                    lowMax = y
                }
            }
        }
        val height0 = if (highMin != Double.MAX_VALUE && lowMax != -Double.MAX_VALUE) highMin - lowMax else 0.0
        return Eye(width, height, hits, vMin, vMax, 1 / period, e.size, jRms, jPp, height0, (period - jPp).coerceAtLeast(0.0), threshold)
    }
}
