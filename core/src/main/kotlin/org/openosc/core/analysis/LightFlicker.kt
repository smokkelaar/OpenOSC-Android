package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Light flicker from a photodiode or a small solar cell on CH1 (with a load resistor, so the
 * voltage follows the light): the modulation (percent flicker), the flicker index, the
 * stroboscopic visibility measure (SVM, CIE TN 006 / IEC TR 63158) and the IEEE 1789-2015
 * risk zone. LED lamps with a cheap driver flicker at twice the mains frequency; dimmers
 * and some lamps switch with PWM.
 */
object LightFlicker {
    enum class Risk(val label: String) {
        NONE("no observable effect"),
        LOW("low risk"),
        HIGH("high risk"),
    }

    data class Result(
        /** Flicker frequency, null for steady light. */
        val frequency: Double?,
        /** (max − min) / (max + min), 0..1. */
        val modulation: Double,
        /** Area above the mean over the total area per period, null for steady light. */
        val flickerIndex: Double?,
        /** Stroboscopic visibility measure, null when no period was found. */
        val svm: Double?,
        /** Highest frequency the SVM includes (2 kHz, or less when the sample rate limits it). */
        val svmLimit: Double,
        val mean: Double,
        val risk: Risk,
    )

    /** The SVM's threshold for one sinusoidal component (CIE TN 006:2016). */
    fun threshold(f: Double): Double = 1 / (1 + exp(-0.00518 * (f - 306.6))) + 20 * exp(-f / 10)

    /** IEEE 1789-2015 limits for the modulation in percent at [f]: (no observable effect, low risk). */
    fun ieeeLimits(f: Double): Pair<Double, Double> =
        if (f < 90) (0.01 * f) to (0.025 * f) else minOf(100.0, 0.0333 * f) to minOf(100.0, 0.08 * f)

    fun risk(f: Double?, modulation: Double): Risk {
        if (f == null) return Risk.NONE
        val (none, low) = ieeeLimits(f)
        val pct = modulation * 100
        return when {
            pct <= none -> Risk.NONE
            pct <= low -> Risk.LOW
            else -> Risk.HIGH
        }
    }

    private fun quantile(sorted: FloatArray, p: Double): Double = sorted[((sorted.size - 1) * p).roundToInt()].toDouble()

    /** The period in samples (parabolic refinement of the autocorrelation's first strong peak). */
    internal fun period(x: DoubleArray): Double? {
        val n = x.size
        val m = x.average()
        val d = DoubleArray(n) { x[it] - m }
        var r0 = 0.0
        for (v in d) r0 += v * v
        if (r0 <= 0) return null
        val top = n / 2
        val r = DoubleArray(top + 2)
        for (lag in 1..top + 1) {
            if (lag >= n) break
            var s = 0.0
            for (i in 0 until n - lag) s += d[i] * d[i + lag]
            r[lag] = s * n / (n - lag) / r0
        }
        // Past the first dip below zero, so the main lobe at lag 0 does not count.
        var lag = 1
        while (lag < top && r[lag] > 0) lag++
        var best = -1
        while (++lag < top) {
            if (r[lag] > 0.3 && r[lag] >= r[lag - 1] && r[lag] >= r[lag + 1]) {
                best = lag
                break
            }
        }
        if (best < 0) return null
        // The first strong peak can be a sub-harmonic's neighbour: take the highest peak within ±20 %.
        var hi = best
        for (k in best..minOf(top, (best * 1.2).toInt())) if (r[k] > r[hi]) hi = k
        val a = r[hi - 1]
        val b = r[hi]
        val c = r[hi + 1]
        val den = a - 2 * b + c
        return hi + if (den < 0) (0.5 * (a - c) / den).coerceIn(-0.5, 0.5) else 0.0
    }

    /** At most this many points go into the analysis (block averages), so a frame takes a few ms. */
    private const val MAX_POINTS = 4096

    /**
     * Refines the period [p0] from the rising crossings of the middle level (with hysteresis)
     * across the whole record: the Fourier components need it to a fraction of a percent.
     */
    private fun refine(x: DoubleArray, p0: Double, lo: Double, hi: Double): Double {
        val mid = (lo + hi) / 2
        val hyst = 0.1 * (hi - lo)
        var armed = false
        var first = -1.0
        var last = -1.0
        var count = 0
        for (i in 1 until x.size) {
            if (x[i] < mid - hyst) armed = true
            if (armed && x[i - 1] < mid && x[i] >= mid) {
                val t = i - 1 + (mid - x[i - 1]) / (x[i] - x[i - 1])
                if (first < 0) first = t
                last = t
                count++
                armed = false
            }
        }
        if (count < 3) return p0
        val p = (last - first) / (count - 1)
        return if (abs(p - p0) < 0.25 * p0) p else p0
    }

    fun analyze(v: FloatArray?, dtIn: Double, dark: Double = 0.0): Result? {
        if (v == null || v.size < 64 || dtIn <= 0) return null
        val q = (v.size + MAX_POINTS - 1) / MAX_POINTS
        val dt = dtIn * q
        val x = DoubleArray(v.size / q) { k ->
            var s = 0.0
            for (j in k * q until k * q + q) s += v[j]
            s / q - dark
        }
        val sorted = FloatArray(x.size) { x[it].toFloat() }.also { it.sort() }
        val lo = quantile(sorted, 0.002).coerceAtLeast(0.0)
        val hi = quantile(sorted, 0.998)
        val mean = x.average()
        // No light: the level is lost in the noise.
        if (hi <= 0 || mean < 0.005 || mean < 0.05 * (hi - lo)) return null
        val modulation = ((hi - lo) / (hi + lo)).coerceIn(0.0, 1.0)
        val svmLimit = minOf(2000.0, 0.4 / dt)
        // Steady light: less than 1 % modulation needs no period.
        val p = if (modulation < 0.01) null else period(x)?.let { refine(x, it, lo, hi) }
        if (p == null || p < 2) {
            return Result(null, modulation, null, null, svmLimit, mean, if (modulation < 0.01) Risk.NONE else risk(null, modulation))
        }
        val f = 1 / (p * dt)
        // A whole number of periods for the index and the Fourier components.
        val periods = (x.size / p).toInt().coerceAtLeast(1)
        val len = (periods * p).roundToInt().coerceAtMost(x.size)
        var sum = 0.0
        for (i in 0 until len) sum += x[i]
        val dc = sum / len
        var above = 0.0
        for (i in 0 until len) if (x[i] > dc) above += x[i] - dc
        val index = if (sum > 0) above / sum else null
        // SVM: each harmonic's amplitude relative to the mean, against its visibility threshold.
        var acc = 0.0
        var m = 1
        while (m * f <= 1.01 * svmLimit) {
            var re = 0.0
            var im = 0.0
            val w = 2 * PI * m * periods / len
            // A rotating phasor instead of cos and sin per sample.
            val cw = cos(w)
            val sw = sin(w)
            var c = 1.0
            var sn = 0.0
            for (i in 0 until len) {
                re += x[i] * c
                im += x[i] * sn
                val nc = c * cw - sn * sw
                sn = sn * cw + c * sw
                c = nc
            }
            val cm = 2 * hypot(re, im) / len / dc
            acc += (cm / threshold(m * f)).pow(3.7)
            m++
        }
        val svm = if (m > 1) acc.pow(1 / 3.7) else null
        return Result(f, modulation, index, svm, svmLimit, mean, risk(f, modulation))
    }

    /** 50 or 60 Hz when [f] is about twice (or once) the mains frequency. */
    private fun mainsLink(f: Double): String? {
        for (mains in listOf(50.0, 60.0)) {
            if (abs(f - 2 * mains) < 0.03 * 2 * mains) return "twice the $mains Hz mains: the driver passes the rectified mains ripple"
            if (abs(f - mains) < 0.03 * mains) return "at the $mains Hz mains: a half-wave driver or a fault"
        }
        return null
    }

    fun check(v: FloatArray?, dt: Double, dark: Double?): CheckResult {
        val r = analyze(v, dt, dark ?: 0.0)
            ?: return CheckResult("No light on the sensor (the trace should rise above the dark level).", Verdict.INFO, emptyList())
        val lines = ArrayList<CheckLine>()
        lines += CheckLine("Level", Units.format(r.mean, "V", 3) + if (dark != null && dark != 0.0) " above dark" else "")
        val pct = r.modulation * 100
        if (r.frequency == null) {
            lines += CheckLine("Modulation", "%.2f %%".format(pct), if (pct < 1) Verdict.GOOD else Verdict.WARN)
            val steady = pct < 1
            return CheckResult(
                if (steady) "Steady light: no measurable flicker." else "Varying light without a repeating pattern (a moving shadow, daylight, or a slower time base needed).",
                if (steady) Verdict.GOOD else Verdict.INFO, lines,
            )
        }
        val f = r.frequency
        val (none, low) = ieeeLimits(f)
        lines += CheckLine("Flicker frequency", Units.format(f, "Hz", 3) + (mainsLink(f)?.let { " ($it)" } ?: ""))
        val riskVerdict = when (r.risk) {
            Risk.NONE -> Verdict.GOOD
            Risk.LOW -> Verdict.WARN
            Risk.HIGH -> Verdict.BAD
        }
        lines += CheckLine("Modulation (percent flicker)", "%.1f %%".format(pct), riskVerdict)
        r.flickerIndex?.let { lines += CheckLine("Flicker index", "%.3f".format(it)) }
        lines += CheckLine("IEEE 1789 at this frequency", "no effect ≤ %.1f %%, low risk ≤ %.1f %%: ${r.risk.label}".format(none, low), riskVerdict)
        var verdict = riskVerdict
        if (r.svm == null && f > r.svmLimit) lines += CheckLine("Stroboscopic visibility (SVM)", "0: nothing below ${Units.format(r.svmLimit, "Hz", 2)}", Verdict.GOOD)
        r.svm?.let { s ->
            // The EU ecodesign rules (2019/2020) allow SVM 0.4 for mains LED lamps; SVM 1 is the
            // level an average observer just sees.
            val sv = when {
                s <= 0.4 -> Verdict.GOOD
                s <= 1.0 -> Verdict.WARN
                else -> Verdict.BAD
            }
            lines += CheckLine(
                "Stroboscopic visibility (SVM)",
                "%.2f".format(s) + (if (r.svmLimit < 1999) " (to ${Units.format(r.svmLimit, "Hz", 2)})" else "") + "; EU limit 0.4, visible from 1",
                sv,
            )
            if (sv.ordinal > verdict.ordinal && sv != Verdict.INFO) verdict = sv
        }
        val summary = when (verdict) {
            Verdict.GOOD -> "Flicker at ${Units.format(f, "Hz", 3)} is too small or too fast to notice."
            Verdict.WARN -> "Noticeable flicker at ${Units.format(f, "Hz", 3)}: fine for most, not for a desk or a workshop lathe."
            else -> "Strong flicker at ${Units.format(f, "Hz", 3)}: visible stroboscopic effects; can cause eye strain and headaches."
        }
        return CheckResult(summary, verdict, lines)
    }

    /** A light source for the demo and the tests: the sensor's voltage at time [t]. */
    fun lamp(kind: String, t: Double): Double = when (kind) {
        // A good driver: 0.5 % ripple at 100 Hz.
        "STEADY" -> 0.8 + 0.004 * sin(2 * PI * 100 * t)
        // A cheap capacitor-less driver: the rectified 50 Hz mains on a floor.
        "CHEAP" -> 0.5 + 0.5 * abs(sin(2 * PI * 50 * t))
        // A PWM dimmer at 1 kHz, 30 % on.
        "PWM" -> {
            var ph = (t * 1000) % 1.0
            if (ph < 0) ph += 1.0
            if (ph < 0.3) 1.2 else 0.0
        }
        else -> 0.0
    }
}
