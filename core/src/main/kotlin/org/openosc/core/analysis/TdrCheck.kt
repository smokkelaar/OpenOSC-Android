package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Cable length and fault by time-domain reflectometry: a fast edge from the generator goes
 * through a series resistor into the cable, CH1 watches the cable's input. The edge first
 * rises to a plateau (the cable looks like its characteristic impedance), and when the
 * reflection from the far end comes back the level steps again: up for an open end, down for
 * a short. The delay between the two steps is the round trip.
 */
object TdrCheck {
    const val C = 299_792_458.0

    enum class End { OPEN, SHORT, MATCHED }

    data class Result(
        val roundTrip: Double?,
        val lengthM: Double?,
        val end: End,
        /** The plateau as a share of the level after an open end's reflection (V1 / V2), for the impedance. */
        val plateauShare: Double?,
        /** Time resolution: one sample, in metres of cable. */
        val resolutionM: Double,
        val dt: Double = 0.0,
    )

    private fun median(v: FloatArray, from: Int, to: Int): Double {
        val a = from.coerceIn(0, v.size)
        val b = to.coerceIn(a, v.size)
        if (b <= a) return Double.NaN
        val s = v.copyOfRange(a, b).also { it.sort() }
        return s[s.size / 2].toDouble()
    }

    /** Where [v] crosses [level] between [from] and [to] (interpolated sample index), or null. */
    private fun crossing(v: FloatArray, from: Int, to: Int, level: Double): Double? {
        val up = v[to.coerceAtMost(v.size - 1)] > v[from.coerceAtLeast(0)]
        for (i in maxOf(from, 1)..minOf(to, v.size - 1)) {
            val a = v[i - 1]
            val b = v[i]
            if (if (up) (a < level && b >= level) else (a > level && b <= level)) {
                return i - 1 + ((level - a) / (b - a)).coerceIn(0.0, 1.0)
            }
        }
        return null
    }

    fun analyze(v: FloatArray?, dt: Double, velocityFactor: Double): Result? {
        if (v == null || v.size < 32 || dt <= 0) return null
        val n = v.size
        val v0 = median(v, 0, maxOf(4, n / 20))
        val vmax = v.max().toDouble()
        if (vmax - v0 < 0.05) return null
        // The launch edge: the first crossing of 30 % of the way up.
        val th = v0 + 0.3 * (vmax - v0)
        var k = 1
        while (k < n && v[k] < th) k++
        if (k >= n - 4) return null
        // Its slope and where it ends: the largest step nearby, then where the slope fades.
        val d = DoubleArray(n) { i -> if (i in 1 until n - 1) (v[i + 1] - v[i - 1]) / 2.0 else 0.0 }
        var peak = k
        for (i in maxOf(1, k - 3)..minOf(n - 2, k + 3)) if (d[i] > d[peak]) peak = i
        val dl = d[peak]
        if (dl <= 0) return null
        var endA = peak
        while (endA < n - 2 && d[endA] > 0.2 * dl) endA++
        var startA = peak
        while (startA > 1 && d[startA] > 0.2 * dl) startA--
        // The reflection: the next large slope, either way, before the end of the record.
        var refl = -1
        var best = 0.0
        for (i in endA + 1 until n - 1) {
            if (abs(d[i]) > best) {
                best = abs(d[i])
                refl = i
            }
        }
        val resolution = C * velocityFactor * dt / 2
        if (refl < 0 || best < 0.2 * dl) {
            return Result(null, null, End.MATCHED, null, resolution, dt)
        }
        var startB = refl
        while (startB > endA && abs(d[startB]) > 0.2 * best) startB--
        var endB = refl
        while (endB < n - 2 && abs(d[endB]) > 0.2 * best) endB++
        val v1 = median(v, endA, maxOf(endA + 1, startB + 1))
        val v2 = median(v, endB, minOf(n, endB + maxOf(4, (endB - endA))))
        val t1 = crossing(v, startA - 1, endA + 1, (v0 + v1) / 2) ?: return null
        val t2 = crossing(v, startB - 1, endB + 1, (v1 + v2) / 2) ?: return null
        val rt = (t2 - t1) * dt
        val end = if (v2 > v1) End.OPEN else End.SHORT
        val share = if (end == End.OPEN && v2 - v0 > 0) (v1 - v0) / (v2 - v0) else null
        return Result(rt, C * velocityFactor * rt / 2, end, share, resolution, dt)
    }

    /**
     * Averages the round trip over frames: the generator runs freely against the sample clock,
     * so each frame catches the edges at another phase and the mean is finer than one sample.
     * Starts over when the far end changes or the length jumps (another cable).
     */
    class Averager(private val size: Int = 64) {
        private val times = ArrayDeque<Double>()
        private var end: End? = null

        fun add(r: Result): Pair<Double, Double>? {
            val rt = r.roundTrip ?: return null.also { clear() }
            val m = mean()
            if (r.end != end || (m != null && abs(rt - m) > 0.1 * m + 3 * r.dt)) clear()
            end = r.end
            times.addLast(rt)
            while (times.size > size) times.removeFirst()
            val mm = mean()!!
            val sd = if (times.size < 2) 0.0 else kotlin.math.sqrt(times.sumOf { (it - mm) * (it - mm) } / (times.size - 1))
            return mm to sd
        }

        val count get() = times.size

        private fun mean(): Double? = if (times.isEmpty()) null else times.average()

        fun clear() {
            times.clear()
            end = null
        }
    }

    fun check(v: FloatArray?, dt: Double, velocityFactor: Double?, avg: Averager? = null): CheckResult {
        val vf = velocityFactor?.takeIf { it in 0.3..1.0 } ?: 0.66
        val r = analyze(v, dt, vf)
            ?: return CheckResult("Waiting for the edge (generator square through the series resistor into the cable).", Verdict.INFO, emptyList())
        val lines = ArrayList<CheckLine>()
        if (r.end == End.MATCHED || r.lengthM == null) {
            avg?.clear()
            lines += CheckLine("Reflection", "none in view")
            lines += CheckLine("Resolution", Units.format(r.resolutionM, "m", 2) + " per sample")
            return CheckResult(
                "No reflection: the far end is terminated with the cable's impedance, or the cable is longer than the screen shows (use a slower time base).",
                Verdict.INFO, lines,
            )
        }
        val mean = avg?.add(r)
        val length = mean?.let { C * vf * it.first / 2 } ?: r.lengthM
        lines += CheckLine("Round trip", Units.format(mean?.first ?: r.roundTrip, "s", 3))
        lines += CheckLine("Length", Units.format(length, "m", 3) + " (velocity factor ${"%.2f".format(vf)})", Verdict.GOOD)
        if (mean != null && avg.count >= 2) {
            lines += CheckLine("Mean of", "${avg.count} frames, ± ${Units.format(C * vf * mean.second / 2, "m", 2)} spread")
        }
        lines += CheckLine("Far end", if (r.end == End.OPEN) "open (or a higher impedance)" else "short (or a lower impedance)")
        r.plateauShare?.let { s ->
            // An open end doubles the arriving wave; at the source it is re-reflected by
            // Γs = (Rs − Z0)/(Rs + Z0), so V2/V1 = 2 + Γs.
            val gs = 1 / s - 2
            if (gs > -0.9 && gs < 0.9) lines += CheckLine("Cable impedance ≈", "${(50 * (1 - gs) / (1 + gs)).roundToInt()} Ω with a 50 Ω source")
        }
        val res = r.resolutionM
        lines += CheckLine("Resolution", Units.format(res, "m", 2) + " per sample" + if (res > 0.05 * length) " (ETS in Display gives finer steps)" else if (avg != null) ", finer in the mean" else "")
        val summary = "${Units.format(length, "m", 3)} to " + (if (r.end == End.OPEN) "an open end or a break" else "a short or a crushed spot") + "."
        return CheckResult(summary, Verdict.GOOD, lines)
    }

    /**
     * The voltage at the input of a cable [lengthM] long (impedance [z0], far end [end]),
     * driven through [rs] by a step of [vs] at t = 0 with a rise time [rise]: for the demo and
     * the tests. One reflection; the source end is matched or not, further echoes are small.
     */
    fun inputVoltage(t: Double, lengthM: Double, vf: Double, z0: Double, rs: Double, end: End, vs: Double, rise: Double): Double {
        fun step(x: Double) = if (x <= 0) 0.0 else if (x >= rise) 1.0 else x / rise
        val launch = vs * z0 / (rs + z0)
        val rt = 2 * lengthM / (C * vf)
        val gammaL = when (end) {
            End.OPEN -> 1.0
            End.SHORT -> -1.0
            End.MATCHED -> 0.0
        }
        // The reflection arrives back at the source and is partly re-reflected there; to first order:
        val back = launch * gammaL * (1 + (rs - z0) / (rs + z0))
        return launch * step(t) + back * step(t - rt)
    }
}
