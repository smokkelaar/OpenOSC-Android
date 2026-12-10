package org.openosc.core.analysis

import org.openosc.core.dsp.Measurement
import org.openosc.core.dsp.MeasurementSet
import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.sqrt

/** One frame that did not look like the others. */
data class Anomaly(
    val seq: Long,
    val atMs: Long,
    val channel: Int,
    /** What stood out: a measurement's label, or "shape". */
    val what: String,
    val value: Double,
    val normal: Double,
    /** How far out, in robust standard deviations. */
    val score: Double,
    val text: String,
)

/**
 * Finds the odd frame out without a reference waveform. It first learns what normal frames
 * look like (a handful of measurements per channel and the trace's shape), then scores each
 * new frame against the median and spread of the recent normal ones: a frame that departs by
 * more than [sensitivity] robust standard deviations is reported. Odd frames are not learned,
 * slow drift is. A change of time base or record length starts the learning again.
 */
class AnomalyHunter(private val learnFrames: Int = 24, private val window: Int = 160) {
    var sensitivity = 6.0

    private class Stat {
        val values = ArrayDeque<Double>()
        var seen = 0
    }

    private val stats = HashMap<String, Stat>()
    private val shapes = HashMap<Int, DoubleArray>()
    private var timing: Pair<Double, Int>? = null

    /** Odd frames in a row after which the change is taken as the new normal and learned. */
    var persist = 8
    private var consecutive = 0

    /** How often a lasting change made it learn again. */
    var relearned = 0
        private set

    var checked = 0
        private set
    var normalFrames = 0
        private set
    val learning: Boolean get() = normalFrames < learnFrames
    val learnProgress: Double get() = (normalFrames.toDouble() / learnFrames).coerceAtMost(1.0)

    fun reset() {
        consecutive = 0
        stats.clear()
        shapes.clear()
        timing = null
        checked = 0
        normalFrames = 0
    }

    /**
     * Scores one frame. Returns the strongest finding, or null for a normal frame (and while
     * learning, when every frame is taken as normal).
     */
    fun offer(seq: Long, traces: Map<Int, DisplayTrace>, measurements: Map<Int, MeasurementSet>, nowMs: Long = System.currentTimeMillis()): Anomaly? {
        val chans = traces.keys.filter { it in 1..2 }.sorted()
        if (chans.isEmpty()) return null
        val t0 = traces[chans.first()]!!
        val tm = t0.dt to t0.count
        if (timing != tm) {
            reset()
            timing = tm
        }
        // Gather this frame's features.
        val features = ArrayList<Triple<String, Int, Double>>() // key, channel, value
        val shapeNow = HashMap<Int, DoubleArray>()
        for (ch in chans) {
            val m = measurements[ch]
            if (m != null) {
                for (f in FEATURES) {
                    val v = m[f] ?: continue
                    if (!v.isFinite()) continue
                    if (f in TIMED && (m[Measurement.CYCLES] ?: 0.0) < 2) continue
                    features += Triple("$ch:${f.name}", ch, v)
                }
            }
            val shape = resample(traces[ch]!!)
            shapeNow[ch] = shape
            shapes[ch]?.let { mean -> features += Triple("$ch:SHAPE", ch, rmsDiff(shape, mean)) }
        }
        checked++
        var worst: Anomaly? = null
        if (!learning) {
            for ((key, ch, v) in features) {
                val st = stats[key] ?: continue
                if (st.values.size < learnFrames / 2) continue
                val med = median(st.values)
                val spread = 1.4826 * median(st.values.map { abs(it - med) })
                val floor = floorFor(key, ch, med)
                val z = (v - med) / maxOf(spread, floor)
                val score = if (key.endsWith("SHAPE")) z else abs(z) // the shape only counts when it is further off
                if (score > sensitivity && (worst == null || score > worst.score)) {
                    worst = Anomaly(seq, nowMs, ch, label(key), v, med, score, describe(key, ch, v, med))
                }
            }
        }
        if (worst != null) {
            if (++consecutive >= persist) {
                // Not a glitch but a lasting change (a new setting or a new circuit state).
                val c = checked
                reset()
                timing = tm
                checked = c
                relearned++
            }
        } else {
            consecutive = 0
            // A normal frame: it joins the baseline.
            normalFrames++
            for ((key, _, v) in features) {
                val st = stats.getOrPut(key) { Stat() }
                st.values.addLast(v)
                st.seen++
                while (st.values.size > window) st.values.removeFirst()
            }
            for ((ch, s) in shapeNow) {
                val mean = shapes[ch]
                if (mean == null) {
                    shapes[ch] = s.copyOf()
                } else {
                    val a = if (normalFrames < learnFrames) 1.0 / normalFrames else 0.05
                    for (i in mean.indices) mean[i] += (s[i] - mean[i]) * a
                }
            }
        }
        return worst
    }

    /** The smallest spread that counts, so a very steady signal does not flag rounding noise. */
    private fun floorFor(key: String, ch: Int, med: Double): Double {
        val vpp = stats["$ch:VPP"]?.values?.let { if (it.isEmpty()) null else median(it) } ?: abs(med)
        return when (key.substringAfter(':')) {
            "VPP", "MEAN", "RMS", "MAX", "MIN" -> maxOf(0.005 * vpp, 1e-4) // about one ADC step
            "DUTY" -> 0.5
            "OVERSHOOT" -> 2.0
            "SHAPE" -> maxOf(0.002 * vpp, 1e-4)
            "FREQ" -> maxOf(0.001 * abs(med), 1e-12)
            else -> maxOf(0.005 * abs(med), 1e-12) // pulse widths: 0.5 %
        }
    }

    private fun label(key: String): String = when (val f = key.substringAfter(':')) {
        "SHAPE" -> "shape"
        else -> Measurement.valueOf(f).label
    }

    private fun describe(key: String, ch: Int, v: Double, med: Double): String {
        val f = key.substringAfter(':')
        if (f == "SHAPE") {
            val vpp = stats["$ch:VPP"]?.values?.let { if (it.isEmpty()) null else median(it) }
            val rel = if (vpp != null && vpp > 0) " (${"%.0f".format(100 * v / vpp)} % of Vpp)" else ""
            return "CH$ch shape differs from the usual trace by ${Units.format(v, "V", 3)} RMS$rel"
        }
        val m = Measurement.valueOf(f)
        fun fmt(x: Double) = if (m.unit == "%") String.format(java.util.Locale.ROOT, "%.1f %%", x) else Units.format(x, m.unit, 4)
        return "CH$ch ${m.label} ${fmt(v)} (usually ${fmt(med)})"
    }

    companion object {
        val FEATURES = listOf(
            Measurement.VPP, Measurement.MAX, Measurement.MIN, Measurement.MEAN, Measurement.RMS,
            Measurement.FREQ, Measurement.DUTY, Measurement.POS_WIDTH, Measurement.NEG_WIDTH, Measurement.OVERSHOOT,
        )
        private val TIMED = setOf(Measurement.FREQ, Measurement.DUTY, Measurement.POS_WIDTH, Measurement.NEG_WIDTH)
        private const val SHAPE_POINTS = 256

        /** The trace as [SHAPE_POINTS] bucket means (peak data: bucket midpoints). */
        fun resample(t: DisplayTrace): DoubleArray {
            val v = t.samples()
            val out = DoubleArray(SHAPE_POINTS)
            if (v.isEmpty()) return out
            for (k in 0 until SHAPE_POINTS) {
                val a = (k.toLong() * v.size / SHAPE_POINTS).toInt()
                val b = maxOf(a + 1, ((k + 1).toLong() * v.size / SHAPE_POINTS).toInt()).coerceAtMost(v.size)
                var s = 0.0
                for (i in a until b) s += v[i]
                out[k] = s / (b - a)
            }
            return out
        }

        fun rmsDiff(a: DoubleArray, b: DoubleArray): Double {
            var s = 0.0
            for (i in a.indices) {
                val d = a[i] - b[i]
                s += d * d
            }
            return sqrt(s / a.size)
        }

        fun median(xs: Collection<Double>): Double {
            if (xs.isEmpty()) return 0.0
            val s = xs.sorted()
            val n = s.size
            return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
        }
    }
}
