package org.openosc.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Equivalent-time sampling for repetitive signals. The meter's sample clock is not locked to
 * the signal, so every trigger lands at a different fraction of a sample. Finding that
 * fraction (the trigger crossing, sinc-interpolated) and dropping each frame's samples into a
 * grid [factor] times finer rebuilds the waveform at [factor] times the sample rate, the way
 * sampling scopes reach past their ADC. Only for signals that repeat exactly; the coverage
 * says how much of the fine grid has been filled.
 */
class EtsAccumulator(factor: Int) {
    val factor: Int = factor.coerceIn(2, 64)
    private var count = 0
    private var dt = 0.0
    private var gridT0 = 0.0
    private var level = 0f
    private var bins = 0
    private var f = this.factor
    private val sums = HashMap<Int, DoubleArray>()
    private val hits = HashMap<Int, IntArray>()

    /** Frames that found a crossing and were added. */
    var frames = 0
        private set

    fun reset() {
        count = 0
        sums.clear()
        hits.clear()
        frames = 0
    }

    /** Fraction of the fine grid that holds at least one sample. */
    fun coverage(): Double {
        val h = hits.values.firstOrNull() ?: return 0.0
        return h.count { it > 0 }.toDouble() / h.size
    }

    /**
     * Adds one frame. [ref] is the channel whose rising crossing of its mid level, nearest the
     * trigger (t = 0), aligns the frames. Returns false when the frame was not usable.
     */
    fun add(traces: Map<Int, DisplayTrace>, ref: Int): Boolean {
        val r = traces[ref] ?: traces.values.firstOrNull() ?: return false
        if (r.max != null || r.count < 16) return false
        if (count != r.count || abs(dt - r.dt) > 1e-15 * (1 + abs(dt)) || sums.keys != traces.keys) {
            reset()
            count = r.count
            dt = r.dt
            gridT0 = r.t0
            var lo = Float.MAX_VALUE
            var hi = -Float.MAX_VALUE
            for (v in r.min) {
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            if (hi - lo <= 0f) return false
            level = (lo + hi) / 2
            // Keep the fine grid within reason on long frames.
            f = factor
            while (f > 2 && (count - 1L) * f + 1 > MAX_BINS) f /= 2
            bins = (count - 1) * f + 1
            for (ch in traces.keys) {
                sums[ch] = DoubleArray(bins)
                hits[ch] = IntArray(bins)
            }
        }
        val tc = crossing(r.min, r.t0, r.dt, level) ?: return false
        val fdt = dt / f
        for ((ch, t) in traces) {
            if (t.max != null || t.count != count) continue
            val s = sums[ch] ?: continue
            val h = hits[ch] ?: continue
            // Sample i sits at t0 + i·dt; aligned on the crossing it moves to t0 + i·dt − tc.
            val offset = (t.t0 - tc - gridT0) / fdt
            for (i in 0 until t.count) {
                val b = (i * f + offset).roundToInt()
                if (b < 0 || b >= bins) continue
                val v = t.min[i].toDouble()
                if (h[b] >= CAP) {
                    // A running mean over the last CAP hits, so a slowly changing signal follows.
                    s[b] = s[b] * (CAP - 1) / CAP + v
                } else {
                    s[b] += v
                    h[b]++
                }
            }
        }
        frames++
        return true
    }

    /** The rebuilt traces, empty bins bridged linearly; null until something was added. */
    fun result(): Map<Int, DisplayTrace>? {
        if (frames == 0) return null
        val out = LinkedHashMap<Int, DisplayTrace>()
        val fdt = dt / f
        for ((ch, s) in sums) {
            val h = hits[ch]!!
            val y = FloatArray(bins)
            var last = -1
            for (b in 0 until bins) {
                if (h[b] == 0) continue
                y[b] = (s[b] / h[b]).toFloat()
                if (last < 0) {
                    for (k in 0 until b) y[k] = y[b]
                } else if (b - last > 1) {
                    for (k in last + 1 until b) y[k] = y[last] + (y[b] - y[last]) * (k - last) / (b - last)
                }
                last = b
            }
            if (last < 0) continue
            for (k in last + 1 until bins) y[k] = y[last]
            out[ch] = DisplayTrace(ch, gridT0, fdt, y, null)
        }
        return out
    }

    companion object {
        const val MAX_BINS = 131_072L
        private const val CAP = 16

        /**
         * Time of the rising crossing of [level] nearest t = 0, refined with a Lanczos-windowed
         * sinc between the two samples around it. Null when there is none near the trigger.
         */
        fun crossing(x: FloatArray, t0: Double, dt: Double, level: Float): Double? {
            val n = x.size
            val i0 = (-t0 / dt).roundToInt().coerceIn(0, n - 2)
            val w = n / 4
            var best = -1
            for (d in 0..w) {
                for (k in intArrayOf(i0 - d, i0 + d)) {
                    if (k < 0 || k >= n - 1) continue
                    if (x[k] < level && x[k + 1] >= level) {
                        best = k
                        break
                    }
                }
                if (best >= 0) break
            }
            if (best < 0) return null
            // Walk the band-limited curve between the two samples in fine steps.
            val steps = 64
            var prevU = best.toDouble()
            var prev = sincAt(x, prevU)
            for (s in 1..steps) {
                val u = best + s.toDouble() / steps
                val v = sincAt(x, u)
                if (prev < level && v >= level) {
                    val frac = if (v != prev) (level - prev) / (v - prev) else 0.0
                    return t0 + (prevU + frac / steps) * dt
                }
                prev = v
                prevU = u
            }
            // The interpolated curve did not cross (ringing): fall back to a straight line.
            val a = x[best]
            val b = x[best + 1]
            return t0 + (best + (level - a) / (b - a).toDouble()) * dt
        }

        private const val LOBES = 6

        private fun sincAt(x: FloatArray, u: Double): Double {
            val c = floor(u).toInt()
            var acc = 0.0
            var wsum = 0.0
            for (j in c - LOBES + 1..c + LOBES) {
                if (j < 0 || j >= x.size) continue
                val d = u - j
                val k = lanczos(d)
                acc += x[j] * k
                wsum += k
            }
            return if (wsum != 0.0) acc / wsum else x[c.coerceIn(0, x.size - 1)].toDouble()
        }

        private fun lanczos(d: Double): Double {
            if (abs(d) < 1e-12) return 1.0
            if (abs(d) >= LOBES) return 0.0
            val p = PI * d
            return sin(p) / p * sin(p / LOBES) / (p / LOBES)
        }
    }
}
