package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A car's 12 V system from the battery posts: the resting state of charge, the charging
 * voltage with the alternator's ripple (an open rectifier diode leaves a tell-tale pattern),
 * and the cranking dip with the relative compression of the cylinders: every compression
 * stroke loads the starter, so each cylinder leaves one dip in the battery voltage, and a
 * weak cylinder leaves a shallower one.
 */
object CarChecks {
    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)
    private fun waiting(text: String) = CheckResult(text, Verdict.INFO, emptyList())

    /** Rest voltage to state of charge for a lead-acid battery (an hour or more after driving). */
    private val SOC = listOf(11.51 to 10, 11.66 to 20, 11.81 to 30, 11.96 to 40, 12.10 to 50, 12.24 to 60, 12.37 to 70, 12.50 to 80, 12.62 to 90, 12.73 to 100)

    fun stateOfCharge(v: Double): Int {
        if (v <= SOC.first().first) return 0
        if (v >= SOC.last().first) return 100
        val k = SOC.indexOfFirst { it.first >= v }
        val (v0, s0) = SOC[k - 1]
        val (v1, s1) = SOC[k]
        return (s0 + (s1 - s0) * (v - v0) / (v1 - v0)).roundToInt()
    }

    /** The [p] quantile of [v] (0..1). */
    private fun quantile(v: FloatArray, p: Double): Double {
        val s = v.copyOf().also { it.sort() }
        return s[((s.size - 1) * p).roundToInt()].toDouble()
    }

    /** [v] averaged over [w] samples (centred). */
    internal fun smooth(v: FloatArray, w: Int): FloatArray {
        if (w <= 1) return v.copyOf()
        val out = FloatArray(v.size)
        var sum = 0.0
        val half = w / 2
        // Running sum over [i - half, i + half].
        for (i in 0 until minOf(v.size, half + 1)) sum += v[i]
        var lo = 0
        var hi = minOf(v.size - 1, half)
        for (i in v.indices) {
            out[i] = (sum / (hi - lo + 1)).toFloat()
            val nh = i + 1 + half
            if (nh < v.size) { sum += v[nh]; hi = nh }
            val nl = i + 1 - half
            if (nl > 0 && nl - 1 >= lo) { sum -= v[nl - 1]; lo = nl }
        }
        return out
    }

    /**
     * The period of the strongest repetition of [x] (mean removed) between [minLag] and
     * [maxLag] samples: the first autocorrelation peak above 35 % of the zero-lag value.
     */
    internal fun period(x: FloatArray, minLag: Int, maxLag: Int): Int? {
        val n = x.size
        if (n < 8 || maxLag <= minLag) return null
        val m = x.average()
        val d = DoubleArray(n) { x[it] - m }
        var r0 = 0.0
        for (v in d) r0 += v * v
        if (r0 <= 0) return null
        val top = minOf(maxLag, n / 2)
        val r = DoubleArray(top + 2)
        for (lag in minLag.coerceAtLeast(1)..top + 1) {
            if (lag >= n) break
            var s = 0.0
            for (i in 0 until n - lag) s += d[i] * d[i + lag]
            r[lag] = s * n / (n - lag) / r0
        }
        for (lag in (minLag + 1).coerceAtLeast(2)..top) {
            if (r[lag] > 0.35 && r[lag] >= r[lag - 1] && r[lag] >= r[lag + 1]) {
                // Parabolic refinement is not needed at these sample counts.
                return lag
            }
        }
        return null
    }

    /** Local maxima of [x] in [from, to) that rise at least [prom] above the dips on both sides (searched up to 8 × [reach] samples away). */
    internal fun countPeaks(x: FloatArray, from: Int, to: Int, prom: Double, reach: Int): Int {
        var count = 0
        var i = maxOf(from, 1)
        while (i < minOf(to, x.size - 1)) {
            val v = x[i]
            if (v >= x[i - 1] && v > x[i + 1]) {
                // The drop on both sides before the signal climbs above this peak again.
                var l = i - 1
                var lmin = v
                while (l >= 0 && x[l] <= v && i - l < 8 * reach) { lmin = minOf(lmin, x[l]); l-- }
                var r = i + 1
                var rmin = v
                while (r < x.size && x[r] <= v && r - i < 8 * reach) { rmin = minOf(rmin, x[r]); r++ }
                if (v - maxOf(lmin, rmin) >= prom) {
                    count++
                    i += reach
                    continue
                }
            }
            i++
        }
        return count
    }

    /**
     * Peak-to-trough height of each period of [x], one window per period centred on a dip
     * ([dips]) or on a peak, so each window holds exactly one of them and nothing of its
     * neighbours.
     */
    internal fun humps(x: FloatArray, p: Int, dips: Boolean = true): List<Double> {
        if (p < 2 || x.size < 3 * p) return emptyList()
        var c = 0
        for (i in 0 until p) if (if (dips) x[i] < x[c] else x[i] > x[c]) c = i
        var start = c - p / 2
        if (start < 0) start += p
        val out = ArrayList<Double>()
        var a = start
        while (a + p <= x.size) {
            var lo = Float.MAX_VALUE
            var hi = -Float.MAX_VALUE
            for (i in a until a + p) {
                lo = minOf(lo, x[i])
                hi = maxOf(hi, x[i])
            }
            out += (hi - lo).toDouble()
            a += p
        }
        return out
    }

    /**
     * Battery at rest, or charging with the engine running: CH1 on the battery posts. With AC
     * coupling (no DC level) only the ripple is judged.
     */
    fun charging(v: FloatArray?, dt: Double): CheckResult {
        if (v == null || v.size < 256 || dt <= 0) return waiting("Waiting for the battery voltage (CH1 on the + post, ground on −)…")
        val mean = v.average()
        val ac = abs(mean) < 1.0
        if (!ac && mean < 6.0) return waiting("Waiting for the battery voltage (CH1 on the + post, ground on −)…")
        // Ripple without the ignition spikes: the 0.5 % and 99.5 % points.
        val ripple = quantile(v, 0.995) - quantile(v, 0.005)
        val lines = ArrayList<CheckLine>()
        val running = ac || mean >= 13.2
        var verdict: Verdict
        val summary: String
        if (!running) {
            val soc = stateOfCharge(mean)
            verdict = when {
                mean >= 12.4 -> Verdict.GOOD
                mean >= 12.2 -> Verdict.WARN
                else -> Verdict.BAD
            }
            lines += CheckLine("Battery at rest", fmt(mean, "V", 4), verdict)
            lines += CheckLine("State of charge ≈", "$soc %", verdict)
            lines += CheckLine("Note", "Valid after an hour or more without driving or charging.")
            summary = when (verdict) {
                Verdict.GOOD -> "Battery charged ($soc %). Start the engine to check the alternator."
                Verdict.WARN -> "Battery about half charged ($soc %): charge it before judging it."
                else -> "Battery flat or failing ($soc %)."
            }
            return CheckResult(summary, verdict, lines)
        }
        verdict = Verdict.GOOD
        val notes = ArrayList<String>()
        if (!ac) {
            val vv = when {
                mean > 15.0 -> Verdict.BAD
                mean > 14.8 -> Verdict.WARN
                mean >= 13.8 -> Verdict.GOOD
                else -> Verdict.WARN
            }
            lines += CheckLine("Charging voltage", fmt(mean, "V", 4), vv)
            verdict = worse(verdict, vv)
            when {
                mean > 14.8 -> notes += "overcharging: voltage regulator"
                mean < 13.8 -> notes += "low charge voltage: alternator, belt or wiring (a smart alternator may be resting)"
            }
        }
        val rv = when {
            ripple > 0.5 -> Verdict.BAD
            ripple > 0.25 -> Verdict.WARN
            else -> Verdict.GOOD
        }
        lines += CheckLine("Ripple", fmt(ripple, "V", 3) + " p-p", rv)
        verdict = worse(verdict, rv)
        // The rectifier's humps: six per electrical turn, all alike when every diode works.
        val step = maxOf(1, v.size / 8192)
        val x = if (step == 1) v else FloatArray(v.size / step) { v[it * step] }
        val xdt = dt * step
        val w = maxOf(1, (2e-5 / xdt).roundToInt())
        val s = smooth(x, w)
        // Noise left after smoothing: what the smoothing took out (noise and ADC steps), shrunk by √w.
        var res = 0.0
        for (i in x.indices) res += (x[i] - s[i]).toDouble().let { it * it }
        val noise = kotlin.math.sqrt(res / x.size / w)
        val p = period(s, (1.0 / 8000 / xdt).roundToInt().coerceAtLeast(2), (1.0 / 60 / xdt).roundToInt())
        if (rv == Verdict.BAD) notes += "large ripple: a rectifier or stator fault, or a battery that no longer smooths it"
        if (p != null && ripple > 0.05) {
            // A healthy bridge repeats every hump. When the pattern only repeats after several
            // humps, some humps differ: one diode or phase is not doing its share.
            // Count humps on a copy smoothed over a twelfth of the period: enough to hide ADC
            // steps and noise on a single hump, little enough to keep six humps in a period.
            val w2 = maxOf(w, p / 12)
            val sc = smooth(x, w2)
            var res2 = 0.0
            for (i in x.indices) res2 += (x[i] - sc[i]).toDouble().let { it * it }
            val noise2 = kotlin.math.sqrt(res2 / x.size / w2)
            val prom = maxOf(0.06 * (sc.max() - sc.min()), 6 * noise2, 6 * noise)
            val periods = (sc.size - 2 * p) / p.toDouble()
            val perPeriod = if (periods >= 2) countPeaks(sc, p, sc.size - p, prom, maxOf(1, p / 12)) / periods else 1.0
            if (perPeriod >= 1.8) {
                lines += CheckLine("Ripple frequency", fmt(perPeriod.roundToInt() / (p * xdt), "Hz", 3))
                lines += CheckLine("Pattern repeats every", "${perPeriod.roundToInt()} humps", Verdict.BAD)
                notes += "the ripple repeats every ${perPeriod.roundToInt()} humps instead of every hump: an open rectifier diode or a weak stator phase"
                verdict = Verdict.BAD
            } else {
                lines += CheckLine("Ripple frequency", fmt(1 / (p * xdt), "Hz", 3))
            }
            val h = if (perPeriod >= 1.8) emptyList() else humps(s, p, dips = false)
            if (h.size >= 6) {
                val sorted = h.sorted()
                val med = sorted[sorted.size / 2]
                val low = sorted[sorted.size / 6]
                val even = if (med > 0) low / med else 1.0
                val hv = if (even < 0.6) Verdict.BAD else if (even < 0.8) Verdict.WARN else Verdict.GOOD
                lines += CheckLine("Humps alike", "%.0f %%".format(100 * even), hv)
                if (hv == Verdict.BAD) notes += "every few humps are much lower: an open rectifier diode or a weak stator phase"
                verdict = worse(verdict, hv)
            }
        }
        summary = when {
            notes.isNotEmpty() -> notes.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
            ac -> "Ripple looks healthy. Use DC coupling to also judge the charging voltage."
            else -> "Charging normally with a clean ripple."
        }
        return CheckResult(summary, verdict, lines)
    }

    /**
     * One capture of a start: CH1 on the battery, a falling trigger below the rest voltage,
     * a few seconds on screen. [cylinders] (optional) turns the dips into an engine speed and
     * finds a weak cylinder.
     */
    fun cranking(v: FloatArray?, dt: Double, cylinders: Int?): CheckResult {
        if (v == null || v.size < 512 || dt <= 0) return waiting("Armed: crank the engine.")
        val n = v.size
        val s = smooth(v, maxOf(1, (3e-3 / dt).roundToInt()))
        val pre = maxOf(8, n / 20)
        val rest = s.copyOfRange(0, pre).average()
        var minAt = 0
        for (i in s.indices) if (s[i] < s[minAt]) minAt = i
        val dip = s[minAt].toDouble()
        if (rest < 6.0 || dip > rest - 0.8) return waiting("Armed: crank the engine (the capture starts on the dip).")
        val lines = ArrayList<CheckLine>()
        val dv = when {
            dip >= 9.6 -> Verdict.GOOD
            dip >= 9.0 -> Verdict.WARN
            else -> Verdict.BAD
        }
        lines += CheckLine("Before the start", fmt(rest, "V", 4))
        lines += CheckLine("Lowest while cranking", fmt(dip, "V", 4), dv)
        var verdict = dv
        val notes = ArrayList<String>()
        if (dv != Verdict.GOOD) notes += "deep dip: a weak battery, a poor connection or a dragging starter"
        // The cranking stretch: from 80 ms after the inrush dip until the voltage recovers.
        val from = (minAt + (0.08 / dt).roundToInt()).coerceAtMost(n - 1)
        var to = from
        while (to < n - 1 && s[to] < rest - 0.3) to++
        val started = to < n - 1 && s.copyOfRange(to, n).average() > 13.2
        val crankSeconds = (to - minAt) * dt
        lines += CheckLine("Cranking time", fmt(crankSeconds, "s", 2))
        val seg = v.copyOfRange(from, to)
        if (seg.size * dt >= 0.3) {
            // Compression dips: 2–40 per second. Remove the slow sag first.
            val step = maxOf(1, seg.size / 8192)
            val x = if (step == 1) seg else FloatArray(seg.size / step) { seg[it * step] }
            val xdt = dt * step
            val fine = smooth(x, maxOf(1, (4e-3 / xdt).roundToInt()))
            val slow = smooth(x, maxOf(3, (0.6 / xdt).roundToInt()))
            val r = FloatArray(fine.size) { fine[it] - slow[it] }
            val p = period(r, (1.0 / 40 / xdt).roundToInt().coerceAtLeast(2), (1.0 / 2 / xdt).roundToInt())
            if (p != null) {
                val f = 1 / (p * xdt)
                lines += CheckLine("Compression dips", fmt(f, "Hz", 3))
                if (cylinders != null && cylinders in 1..16) {
                    val rpm = f * 120 / cylinders
                    val sv = if (rpm < 120) Verdict.WARN else Verdict.GOOD
                    lines += CheckLine("Cranking speed", "${rpm.roundToInt()} rpm", sv)
                    if (sv == Verdict.WARN) notes += "slow cranking"
                    verdict = worse(verdict, sv)
                }
                val h = humps(r, p)
                if (h.size >= 4) {
                    val med = h.sorted()[h.size / 2]
                    val weakest = h.min()
                    val even = if (med > 0) weakest / med else 1.0
                    // Does the weak dip come back every [cylinders] dips?
                    var pattern: Int? = null
                    if (cylinders != null && cylinders >= 2 && h.size >= 2 * cylinders) {
                        val byCyl = DoubleArray(cylinders)
                        val count = IntArray(cylinders)
                        for ((i, x0) in h.withIndex()) {
                            byCyl[i % cylinders] += x0
                            count[i % cylinders]++
                        }
                        val means = DoubleArray(cylinders) { byCyl[it] / count[it] }
                        val lo = means.indices.minBy { means[it] }
                        val others = means.indices.filter { it != lo }.map { means[it] }.average()
                        if (others > 0 && means[lo] / others < 0.85) pattern = ((1 - means[lo] / others) * 100).roundToInt()
                    }
                    val cv = when {
                        pattern != null -> Verdict.BAD
                        even >= 0.8 -> Verdict.GOOD
                        else -> Verdict.WARN
                    }
                    lines += CheckLine("Dips alike", "%.0f %%".format(100 * even), cv)
                    when {
                        pattern != null -> notes += "one cylinder in $cylinders compresses about $pattern % less: check it (compression gauge, valves, rings)"
                        cv == Verdict.WARN -> notes += "uneven compression dips" + if (cylinders == null) " (enter the cylinder count to find which repeats)" else ""
                    }
                    verdict = worse(verdict, cv)
                }
            }
        }
        if (started) {
            val after = s.copyOfRange((to + n) / 2, n).average()
            lines += CheckLine("After the start", fmt(after, "V", 4), if (after >= 13.8 && after <= 14.8) Verdict.GOOD else Verdict.WARN)
        }
        val summary = when {
            notes.isNotEmpty() -> notes.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
            started -> "Strong start: battery, starter and compression look fine."
            else -> "Battery and starter look fine; compression dips are even."
        }
        return CheckResult(summary, verdict, lines)
    }

    private fun worse(a: Verdict, b: Verdict): Verdict {
        fun rank(v: Verdict) = when (v) {
            Verdict.BAD -> 3
            Verdict.WARN -> 2
            Verdict.GOOD -> 1
            Verdict.INFO -> 0
        }
        return if (rank(b) > rank(a)) b else a
    }
}
