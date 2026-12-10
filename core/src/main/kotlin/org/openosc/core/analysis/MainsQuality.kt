package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mains voltage quality through a small transformer (never on the mains itself): frequency, RMS,
 * crest factor and the harmonics up to the 40th, against the EN 50160 limits for low-voltage
 * networks. A crest factor under √2 means a flat-topped wave, the mark of many rectifier loads
 * (switch-mode supplies) on the same network.
 */
object MainsQuality {
    /** EN 50160 limits for harmonics 2–25 in % of the fundamental (THD over 2–40 ≤ 8 %). */
    private val LIMITS = mapOf(
        2 to 2.0, 3 to 5.0, 4 to 1.0, 5 to 6.0, 6 to 0.5, 7 to 5.0, 8 to 0.5, 9 to 1.5, 10 to 0.5,
        11 to 3.5, 12 to 0.5, 13 to 3.0, 14 to 0.5, 15 to 0.5, 16 to 0.5, 17 to 2.0, 18 to 0.5, 19 to 1.5,
        20 to 0.5, 21 to 0.5, 22 to 0.5, 23 to 1.5, 24 to 0.5, 25 to 1.5,
    )
    const val THD_LIMIT = 8.0

    data class Result(
        val frequency: Double,
        /** Mains-side RMS (the measured RMS times the ratio). */
        val rms: Double,
        val crest: Double,
        /** Harmonic levels in % of the fundamental, index = order (0 and 1 unused). */
        val harmonics: DoubleArray,
        val thd: Double,
        val nominalVoltage: Double,
        val nominalFrequency: Double,
        val cycles: Int,
    )

    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)

    /** "230/12" or "19.2": the transformer's ratio, mains over secondary. */
    fun parseRatio(text: String): Double? {
        val parts = text.split('/', ':').map { it.trim() }.filter { it.isNotEmpty() }
        return when (parts.size) {
            1 -> Units.parse(parts[0])
            2 -> {
                val a = Units.parse(parts[0])
                val b = Units.parse(parts[1])
                if (a != null && b != null && b > 0) a / b else null
            }
            else -> null
        }?.takeIf { it > 0 }
    }

    fun analyze(v: FloatArray?, dt: Double, ratio: Double = 1.0): Result? {
        if (v == null || v.size < 200 || dt <= 0) return null
        val n = v.size
        val mean = v.average()
        // Rising zero crossings with hysteresis, interpolated.
        var span = 0.0
        for (x in v) span = maxOf(span, abs(x - mean))
        if (span <= 0) return null
        val hy = 0.1 * span
        val cross = ArrayList<Double>()
        var armed = false
        for (i in 1 until n) {
            val a = v[i - 1] - mean
            val b = v[i] - mean
            if (b < -hy) armed = true
            if (armed && a < 0 && b >= 0) {
                cross += i - 1 + (-a / (b - a))
                armed = false
            }
        }
        if (cross.size < 3) return null
        val cycles = cross.size - 1
        val periodSamples = (cross.last() - cross.first()) / cycles
        val f = 1 / (periodSamples * dt)
        if (f !in 30.0..80.0) return null
        // Whole cycles only, so the harmonics fall on their own bins.
        val start = cross.first().toInt() + 1
        val end = (cross.last().toInt()).coerceAtMost(n - 1)
        val len = end - start
        if (len < 50) return null
        var sum = 0.0
        for (i in start until end) sum += v[i]
        val dc = sum / len
        var sq = 0.0
        var peak = 0.0
        for (i in start until end) {
            val x = v[i] - dc
            sq += x * x
            peak = maxOf(peak, abs(x))
        }
        val rms = sqrt(sq / len)
        val w = 2 * PI / periodSamples
        val amp = DoubleArray(41)
        for (h in 1..40) {
            // Past half the sample rate there is nothing left to measure.
            if (h * w >= PI) break
            var re = 0.0
            var im = 0.0
            for (i in start until end) {
                val x = v[i] - dc
                re += x * cos(h * w * (i - start))
                im += x * sin(h * w * (i - start))
            }
            amp[h] = 2 * sqrt(re * re + im * im) / len
        }
        val fund = amp[1]
        if (fund <= 0) return null
        val pct = DoubleArray(41) { if (it < 2) 0.0 else amp[it] / fund * 100 }
        val thd = sqrt((2..40).sumOf { pct[it] * pct[it] })
        val mainsRms = rms * ratio
        val nominalV = if (mainsRms < 170) 120.0 else 230.0
        val nominalF = if (f < 55) 50.0 else 60.0
        return Result(f, mainsRms, peak / rms, pct, thd, nominalV, nominalF, (len / periodSamples).toInt())
    }

    fun check(v: FloatArray?, dt: Double, ratio: Double?): CheckResult {
        val r = analyze(v, dt, ratio ?: 1.0) ?: return CheckResult("Waiting for a few mains cycles…", Verdict.INFO, emptyList())
        val lines = mutableListOf<CheckLine>()
        val problems = mutableListOf<String>()
        var verdict = Verdict.GOOD
        fun worse(v: Verdict) {
            if (v == Verdict.BAD || (v == Verdict.WARN && verdict == Verdict.GOOD)) verdict = v
        }
        val df = r.frequency - r.nominalFrequency
        val fVerdict = when {
            abs(df) <= 0.5 -> Verdict.GOOD
            abs(df) <= 1.0 -> Verdict.WARN
            else -> Verdict.BAD
        }
        lines += CheckLine("Frequency", "${fmt(r.frequency, "Hz", 5)} (%+.3f Hz)".format(df), fVerdict)
        if (fVerdict != Verdict.GOOD) problems += "the frequency is %+.2f Hz off (EN 50160: ±0.5 Hz, ±1 %% at most)".format(df)
        worse(fVerdict)
        if (ratio != null) {
            val dv = (r.rms / r.nominalVoltage - 1) * 100
            val vVerdict = when {
                abs(dv) <= 10 -> Verdict.GOOD
                abs(dv) <= 15 -> Verdict.WARN
                else -> Verdict.BAD
            }
            lines += CheckLine("Voltage", "${fmt(r.rms, "V", 4)} (%+.1f %% of %.0f V)".format(dv, r.nominalVoltage), vVerdict)
            if (vVerdict != Verdict.GOOD) problems += "the voltage is %+.0f %% off its nominal %.0f V (EN 50160: ±10 %%)".format(dv, r.nominalVoltage)
            worse(vVerdict)
        } else {
            lines += CheckLine("Secondary", fmt(r.rms, "V", 4) + " rms (enter the ratio for the mains voltage)")
        }
        val flat = r.crest < 1.38
        lines += CheckLine("Crest factor", "%.3f (sine 1.414)".format(r.crest), if (flat) Verdict.WARN else Verdict.GOOD)
        val thdVerdict = when {
            r.thd > THD_LIMIT -> Verdict.BAD
            r.thd > THD_LIMIT / 2 -> Verdict.WARN
            else -> Verdict.GOOD
        }
        lines += CheckLine("THD (2–40)", "%.2f %% (limit 8 %%)".format(r.thd), thdVerdict)
        worse(thdVerdict)
        val over = LIMITS.filter { (h, lim) -> r.harmonics[h] > lim }.keys.sorted()
        // The largest harmonics, each against its limit.
        for (h in (2..25).filter { r.harmonics[it] >= 0.1 }.sortedByDescending { r.harmonics[it] }.take(4).sorted()) {
            val lim = LIMITS[h] ?: continue
            lines += CheckLine("Harmonic $h", "%.2f %% (limit %.1f %%)".format(r.harmonics[h], lim), if (r.harmonics[h] > lim) Verdict.BAD else Verdict.GOOD)
        }
        if (over.isNotEmpty()) {
            problems += "harmonic ${over.joinToString(", ")} above the EN 50160 limit"
            worse(Verdict.BAD)
        }
        val summary = when {
            problems.isNotEmpty() -> problems.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
            flat -> "Within EN 50160, but flat-topped (crest %.2f): many rectifier loads such as switch-mode supplies and LED drivers on this network.".format(r.crest)
            else -> "Clean mains: frequency, voltage and harmonics within EN 50160."
        } + if (flat && problems.isNotEmpty()) " The flat top points at rectifier loads (switch-mode supplies)." else ""
        return CheckResult(summary, verdict, lines)
    }

    /**
     * A demo transformer secondary (12 V nominal for 230 V, so ratio 19.17) at time [t]:
     * CLEAN a sine at 50.02 Hz; FLAT flattened tops (3rd and 5th harmonics of 3.5 and 2.5 %, within the limits);
     * BAD 9 % fifth harmonic and 49.2 Hz.
     */
    fun demoMains(kind: String, t: Double): Double {
        val peak = 230.0 / 19.17 * sqrt(2.0)
        val f = if (kind == "BAD") 49.2 else 50.02
        val w = 2 * PI * f * t
        return when (kind) {
            // Odd harmonics in phase with the fundamental's peaks flatten them.
            "FLAT" -> peak * (sin(w) + 0.035 * sin(3 * w) - 0.025 * sin(5 * w))
            "BAD" -> peak * (sin(w) + 0.09 * sin(5 * w + 0.4))
            else -> peak * sin(w)
        }
    }
}
