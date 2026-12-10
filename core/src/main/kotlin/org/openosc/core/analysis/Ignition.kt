package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * An inductive ignition coil on its primary (the negative terminal the ECU or igniter switches to
 * ground), one firing per capture:
 * - the dwell, while the coil charges, and where the igniter starts to limit the current;
 * - the firing spike: the voltage the spark plug needed, seen through the coil's turns ratio;
 * - the spark (burn) line: how long the spark lasted and at what voltage, and whether the line
 *   rises (resistance in the plug gap, the lead or the boot);
 * - the coil's ringing after the spark: a healthy coil rings three or more times, shorted turns
 *   damp it to one or two.
 */
object Ignition {
    data class Result(
        val battery: Double,
        /** Seconds; null when the dwell started before the capture (then [dwellAtLeast]). */
        val dwell: Double?,
        val dwellAtLeast: Double?,
        /** Time into the dwell at which the igniter starts to limit the current. */
        val currentLimit: Double?,
        val peak: Double,
        val flatTop: Boolean,
        val burnVoltage: Double?,
        /** From the spike to the end of the spark line. */
        val burnTime: Double?,
        /** Slope of the spark line, V per ms. */
        val burnSlope: Double?,
        val oscillations: Int,
        val ringFrequency: Double?,
    )

    fun analyze(samples: FloatArray?, dt: Double): Result? {
        if (samples == null || samples.size < 200 || dt <= 0) return null
        val n = samples.size
        val v = DoubleArray(n) { samples[it].toDouble() }
        var iPk = 0
        for (i in 1 until n) if (v[i] > v[iPk]) iPk = i
        val peak = v[iPk]
        if (peak < 60) return null
        val sorted = v.sortedArray()
        var lsb = Double.MAX_VALUE
        for (i in 1 until n) {
            val g = sorted[i] - sorted[i - 1]
            if (g > 1e-6 && g < lsb) lsb = g
        }
        if (lsb == Double.MAX_VALUE) lsb = 0.0
        // Flat at the top for a while: a clamp in the igniter (or the screen's top).
        var top = 0
        for (i in max(0, iPk - (100e-6 / dt).toInt())..min(n - 1, iPk + (100e-6 / dt).toInt())) {
            if (v[i] >= peak - max(1.5 * lsb, 0.01 * peak)) top++
        }
        val flatTop = top >= 4

        // The battery (or charging) level: the most common level between 8 and 32 V.
        val battery = run {
            val bins = IntArray(48)
            for (x in v) if (x in 8.0..32.0) bins[((x - 8.0) / 0.5).toInt().coerceAtMost(47)]++
            val best = bins.indices.maxBy { bins[it] }
            if (bins[best] < n * 0.03) {
                12.6
            } else {
                val c = 8.0 + (best + 0.5) * 0.5
                // A mean, not a median: the noise dithers the ADC's coarse steps at this V/div.
                v.filter { abs(it - c) <= 2.0 }.average()
            }
        }
        val sm = smooth(v, max(1, (20e-6 / dt).roundToInt()))

        // The dwell: the low stretch just before the spike.
        val low = 0.6 * battery
        var d1 = iPk
        while (d1 > 0 && sm[d1] >= low) d1--
        var dwell: Double? = null
        var dwellAtLeast: Double? = null
        var currentLimit: Double? = null
        if (d1 > 0 && iPk - d1 < (0.5e-3 / dt)) {
            var d0 = d1
            while (d0 > 0 && sm[d0 - 1] < low) d0--
            val len = (d1 - d0 + 1) * dt
            if (d0 == 0) dwellAtLeast = len else dwell = len
            // Current limiting: the switch's voltage steps up once the coil current reaches its limit.
            if (d1 - d0 > 20) {
                val a = d0 + (d1 - d0) / 20
                val b = d1 - (d1 - d0) / 20
                val ws = smooth(v, max(1, (50e-6 / dt).roundToInt()))
                val early = median(ws, a, a + (b - a) / 4)
                val late = median(ws, b - (b - a) * 15 / 100, b)
                if (late - early > max(1.5, 2 * lsb)) {
                    var i = a
                    while (i < b && ws[i] < early + 0.5 * (late - early)) i++
                    if (d0 > 0) currentLimit = (i - d0) * dt
                }
            }
        }

        // The spark line: after the spike falls, until the voltage drops back to the battery.
        var b0 = iPk
        while (b0 < n - 1 && v[b0] > 0.5 * peak) b0++
        b0 = min(n - 1, b0 + max(1, (20e-6 / dt).roundToInt()))
        val probe = min(n - 1, b0 + max(4, (200e-6 / dt).roundToInt()))
        val burnLevel0 = median(v, b0, probe)
        var burnVoltage: Double? = null
        var burnTime: Double? = null
        var burnSlope: Double? = null
        var e = b0
        if (burnLevel0 > battery + 8) {
            val drop = battery + 0.3 * (burnLevel0 - battery)
            e = min(n - 1, b0 + max(2, (100e-6 / dt).roundToInt()))
            while (e < n - 1 && sm[e] >= drop) e++
            if (e < n - 1) {
                burnTime = (e - iPk) * dt
                val lineEnd = max(b0 + 2, e - max(1, (50e-6 / dt).roundToInt()))
                burnVoltage = median(v, b0, lineEnd)
                // Least squares over the line.
                var st = 0.0
                var sv = 0.0
                var stt = 0.0
                var stv = 0.0
                val m = lineEnd - b0 + 1
                for (i in b0..lineEnd) {
                    val t = (i - b0) * dt * 1e3
                    st += t
                    sv += v[i]
                    stt += t * t
                    stv += t * v[i]
                }
                val den = m * stt - st * st
                if (den > 0) burnSlope = (m * stv - st * sv) / den
            }
        }

        // The coil's ringing after the spark: lobes above the battery level.
        var oscillations = 0
        var ringFrequency: Double? = null
        if (burnTime != null) {
            // Lobes of at least 15 % of the first swing (the dip as the spark goes out), so the count
            // does not hang on the noise or the V/div.
            var first = 0.0
            for (i in e..min(n - 1, e + (200e-6 / dt).toInt())) first = max(first, abs(sm[i] - battery))
            val h = max(max(1.0, 2 * lsb), 0.15 * first)
            val end = min(n - 1, e + (3e-3 / dt).toInt())
            var above = false
            val ups = ArrayList<Int>()
            for (i in e..end) {
                if (!above && sm[i] > battery + h) {
                    above = true
                    oscillations++
                    ups += i
                } else if (above && sm[i] < battery) {
                    above = false
                }
            }
            if (ups.size >= 2) ringFrequency = (ups.size - 1) / ((ups.last() - ups.first()) * dt)
        }
        return Result(battery, dwell, dwellAtLeast, currentLimit, peak, flatTop, burnVoltage, burnTime, burnSlope, oscillations, ringFrequency)
    }

    fun check(samples: FloatArray?, dt: Double): CheckResult {
        if (samples == null || dt <= 0) return CheckResult("Waiting for a firing…", Verdict.INFO, emptyList())
        val r = analyze(samples, dt)
            ?: return CheckResult(
                "Waiting for a firing spike (the capture starts on it). Probe the coil's negative with the 10× probe and crank or run the engine.",
                Verdict.INFO, emptyList(),
            )
        val lines = ArrayList<CheckLine>()
        val issues = ArrayList<Pair<Verdict, String>>()
        val batteryVerdict = if (r.battery < 11.0) Verdict.WARN else Verdict.INFO
        lines += CheckLine("Supply", Units.format(r.battery, "V"), batteryVerdict)
        if (batteryVerdict == Verdict.WARN) issues += Verdict.WARN to "low supply at the coil: a weak battery, or a bad feed to the coil"
        when {
            r.dwell != null -> {
                val v = if (r.dwell < 1e-3) Verdict.WARN else Verdict.INFO
                lines += CheckLine("Dwell", Units.format(r.dwell, "s"), v)
                if (v == Verdict.WARN) issues += Verdict.WARN to "short dwell: the coil has little time to charge, so the spark is weak"
            }
            r.dwellAtLeast != null -> lines += CheckLine("Dwell", "over ${Units.format(r.dwellAtLeast, "s")} (started before the screen)")
            else -> lines += CheckLine("Dwell", "not found before the spike")
        }
        r.currentLimit?.let { lines += CheckLine("Current limit", "after ${Units.format(it, "s")} (the coil is fully charged)", Verdict.GOOD) }
        val peakText = Units.format(r.peak, "V") + if (r.flatTop) " (flat top: the igniter's clamp, or the screen's top)" else ""
        if (r.peak < 150 && !r.flatTop) {
            lines += CheckLine("Firing spike", peakText, Verdict.WARN)
            issues += Verdict.WARN to "low firing voltage: a fouled or bridged plug, a lead or boot that tracks to ground, or a rich cylinder"
        } else {
            lines += CheckLine("Firing spike", peakText)
        }
        val burn = r.burnTime
        if (burn == null) {
            lines += CheckLine("Spark line", "none", Verdict.BAD)
            issues += Verdict.BAD to "no spark line after the spike: an open plug lead or secondary winding, or a plug that does not fire"
        } else {
            val bv = when {
                burn < 0.75e-3 -> Verdict.WARN
                burn > 2.5e-3 -> Verdict.WARN
                else -> Verdict.GOOD
            }
            lines += CheckLine("Spark duration", Units.format(burn, "s") + " (typical 1–2 ms)", bv)
            if (burn < 0.75e-3) issues += Verdict.WARN to "short spark: resistance in the secondary (a worn plug's wide gap, a bad lead or boot), or a lean cylinder"
            if (burn > 2.5e-3) issues += Verdict.WARN to "long spark at a low voltage: a fouled or shorted plug, low compression, or a rich cylinder"
            r.burnVoltage?.let { lines += CheckLine("Spark line", Units.format(it, "V")) }
            r.burnSlope?.let { s ->
                if (s > 10) {
                    lines += CheckLine("Spark line slope", "rises %.0f V/ms".format(s), Verdict.WARN)
                    issues += Verdict.WARN to "the spark line rises: resistance in the plug gap, the lead or the boot"
                } else {
                    lines += CheckLine("Spark line slope", "%+.0f V/ms (flat is good)".format(s))
                }
            }
            val ov = if (r.oscillations >= 3) Verdict.GOOD else Verdict.WARN
            lines += CheckLine(
                "Coil oscillations",
                "${r.oscillations}" + (r.ringFrequency?.let { " at ${Units.format(it, "Hz", 3)}" } ?: "") + " (3 or more is healthy)",
                ov,
            )
            if (ov == Verdict.WARN) issues += Verdict.WARN to "few coil oscillations after the spark: shorted turns in the coil"
        }
        val worst = issues.maxByOrNull { it.first.ordinal }
        val summary = worst?.second?.replaceFirstChar { it.uppercase() }?.plus(".")
            ?: "Healthy coil and spark: ${Units.format(burn, "s")} of spark, ${r.oscillations} coil oscillations."
        return CheckResult(summary, worst?.first ?: Verdict.GOOD, lines)
    }

    /**
     * The primary of a coil firing every [period] seconds, the spike at t = 0 (DEMO:CAR IGNITION, and
     * IGNWEAK with shorted turns: a lower spike, a short spark and hardly any ringing). The engine
     * runs, so the supply is the alternator's 14.1 V.
     */
    fun demoPrimary(t: Double, period: Double = 0.15, weak: Boolean = false): Double {
        var y = t % period
        if (y < 0) y += period
        val supply = 14.1
        val dwell = 3.5e-3
        val limitAt = 2.2e-3
        val peak = if (weak) 210.0 else 320.0
        val burnEnd = if (weak) 0.9e-3 else 1.5e-3
        val tau = if (weak) 90e-6 else 350e-6
        val burn = { s: Double -> 36.0 + 3.0 * s / 1e-3 + 1.2 * kotlin.math.sin(2 * PI * 9e3 * s) }
        val start = period - dwell
        return when {
            y >= start -> {
                val s = y - start
                0.6 + 0.15 * s / 1e-3 + if (s > limitAt) 4.5 * (1 - exp(-(s - limitAt) / 0.15e-3)) else 0.0
            }
            y < 4e-6 -> 1.5 + (peak - 1.5) * y / 4e-6
            y < burnEnd -> burn(y) + (peak - burn(y)) * exp(-(y - 4e-6) / 8e-6)
            else -> {
                val s = y - burnEnd
                supply + (burn(burnEnd) - supply) * exp(-s / tau) * cos(2 * PI * 8e3 * s)
            }
        }
    }

    private fun smooth(v: DoubleArray, w: Int): DoubleArray {
        if (w <= 1) return v
        val out = DoubleArray(v.size)
        var s = 0.0
        val h = w / 2
        // Centred moving average.
        val pre = DoubleArray(v.size + 1)
        for (i in v.indices) {
            s += v[i]
            pre[i + 1] = s
        }
        for (i in v.indices) {
            val a = max(0, i - h)
            val b = min(v.size, i + h + 1)
            out[i] = (pre[b] - pre[a]) / (b - a)
        }
        return out
    }

    private fun median(v: DoubleArray, from: Int, to: Int): Double {
        val a = max(0, min(from, to))
        val b = min(v.size - 1, max(from, to))
        val s = v.copyOfRange(a, b + 1).sorted()
        return s[s.size / 2]
    }
}
