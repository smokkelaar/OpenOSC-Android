package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Two classic engine-bay scope tests on one wire each: a fuel injector's control wire (the
 * ECU switches it to ground; on release the coil kicks back with a spike, and the needle
 * closing leaves a small bump), and a narrowband lambda (oxygen) sensor, which should swing
 * between lean (below 0.2 V) and rich (above 0.8 V) quickly and often.
 */
object CarSensors {
    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)
    private fun waiting(text: String) = CheckResult(text, Verdict.INFO, emptyList())

    private fun median(v: FloatArray, from: Int, to: Int): Double {
        val a = from.coerceIn(0, v.size)
        val b = to.coerceIn(a, v.size)
        if (b <= a) return Double.NaN
        val s = v.copyOfRange(a, b).also { it.sort() }
        return s[s.size / 2].toDouble()
    }

    private fun quantile(v: FloatArray, p: Double): Double {
        val s = v.copyOf().also { it.sort() }
        return s[((s.size - 1) * p).roundToInt()].toDouble()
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

    /** Interpolated index where [v] crosses [level] between samples i − 1 and i. */
    private fun at(v: FloatArray, i: Int, level: Double): Double {
        val a = v[i - 1]
        val b = v[i]
        return if (a == b) i.toDouble() else i - 1 + ((level - a) / (b - a)).coerceIn(0.0, 1.0)
    }

    data class Injection(
        val supply: Double,
        val pulseWidth: Double,
        val onVoltage: Double,
        val spike: Double,
        /** How long the spike stays above half its height (the clamp). */
        val clampTime: Double,
        /** The needle's closing bump, in seconds after the switch-off; null when none was seen. */
        val closing: Double?,
        /** True when the voltage rises during the pulse: a peak-and-hold (current-limited) driver. */
        val peakAndHold: Boolean,
        /** Time to the next pulse when the screen holds two. */
        val period: Double?,
    )

    fun injection(v: FloatArray?, dt: Double): Injection? {
        if (v == null || v.size < 64 || dt <= 0) return null
        val n = v.size
        val hi = quantile(v, 0.6)
        if (hi < 6) return null
        // The switch-on: the first fall below half the supply after a stretch at the supply.
        var above = 0
        var drop = -1
        for (i in 1 until n) {
            if (v[i] > 0.8 * hi) above++
            if (above >= 5 && v[i] < 0.5 * hi) {
                drop = i
                break
            }
        }
        if (drop < 0) return null
        val supply = median(v, maxOf(0, drop - n / 5), drop - 2).takeIf { !it.isNaN() } ?: hi
        var off = -1
        for (i in drop + 1 until n) if (v[i] > 0.5 * supply) {
            off = i
            break
        }
        if (off < 0) return null
        val tOn = at(v, drop, 0.5 * supply)
        val tOff = at(v, off, 0.5 * supply)
        val len = off - drop
        val onV = median(v, drop + len / 5, off - maxOf(1, len / 10))
        var high = 0
        for (i in drop + len / 5 until off) if (v[i] > 2.0) high++
        val peakAndHold = high > 0.3 * (off - drop - len / 5)
        // The spike and its clamp.
        val window = minOf(n, off + (3e-3 / dt).toInt().coerceAtLeast(8))
        var peak = off
        for (i in off until window) if (v[i] > v[peak]) peak = i
        val spike = v[peak].toDouble()
        val half = supply + 0.5 * (spike - supply)
        var c0 = peak
        while (c0 > off && v[c0 - 1] > half) c0--
        var c1 = peak
        while (c1 < window - 1 && v[c1 + 1] > half) c1++
        val clamp = (c1 - c0 + 1) * dt
        // The needle's bump: after the spike has decayed, a rise of at least 2 % of the supply
        // above the preceding dip, within 2.5 ms of the switch-off.
        var closing: Double? = null
        if (spike > supply + 5) {
            var k = c1
            val settled = supply + 0.1 * (spike - supply)
            while (k < window - 1 && v[k] > settled) k++
            val sw = (60e-6 / dt).roundToInt().coerceIn(1, 64)
            val s = CarChecks.smooth(v.copyOfRange(k, minOf(n, off + (2.5e-3 / dt).toInt())), sw)
            var low = Float.MAX_VALUE
            var lowAt = -1
            for (i in s.indices) {
                if (s[i] < low) {
                    low = s[i]
                    lowAt = i
                }
                if (lowAt >= 0 && s[i] - low > 0.05 * supply) {
                    // The bump's top: the highest point in the next 0.4 ms.
                    var top = i
                    for (j in i until minOf(s.size, i + (0.4e-3 / dt).toInt() + 1)) if (s[j] > s[top]) top = j
                    closing = (k + top - tOff) * dt
                    break
                }
            }
        }
        // A second switch-on on the screen gives the period.
        var period: Double? = null
        var back = 0
        for (i in off + 1 until n) {
            if (v[i] in (0.8 * supply)..(1.2 * supply)) back++
            if (back >= 5 && v[i] < 0.5 * supply) {
                period = (at(v, i, 0.5 * supply) - tOn) * dt
                break
            }
        }
        return Injection(supply, (tOff - tOn) * dt, onV, spike, clamp, closing, peakAndHold, period)
    }

    fun injector(v: FloatArray?, dt: Double): CheckResult {
        if (v != null && v.size >= 64 && quantile(v, 0.6) < 6 && v.max() < 6) {
            return CheckResult(
                "No battery voltage on the injector wire: a blown fuse, a broken supply wire or an open coil (then the ECU side reads 0 V).",
                Verdict.BAD, listOf(CheckLine("Level", fmt(quantile(v, 0.6), "V"))),
            )
        }
        val r = injection(v, dt) ?: return waiting("Waiting for an injection pulse (the capture starts on the switch-on). Start the engine or crank it.")
        val lines = ArrayList<CheckLine>()
        val notes = ArrayList<String>()
        var verdict = Verdict.GOOD
        val supplyV = if (r.supply < 11.5) Verdict.WARN else Verdict.GOOD
        lines += CheckLine("Supply at the injector", fmt(r.supply, "V", 4), supplyV)
        if (supplyV == Verdict.WARN) notes += "low supply at the injector (wiring or relay)"
        lines += CheckLine("Pulse width (injection time)", fmt(r.pulseWidth, "s"))
        r.period?.let { p ->
            lines += CheckLine("Next pulse after", fmt(p, "s") + " (${(120 / p).roundToInt()} rpm if sequential)")
            lines += CheckLine("Duty", "%.1f %%".format(100 * r.pulseWidth / p))
        }
        val onV = when {
            r.peakAndHold -> Verdict.INFO
            r.onVoltage <= 1.0 -> Verdict.GOOD
            r.onVoltage <= 1.5 -> Verdict.WARN
            else -> Verdict.BAD
        }
        lines += CheckLine("Voltage while open", fmt(r.onVoltage, "V") + if (r.peakAndHold) " (peak-and-hold driver)" else "", onV)
        if (onV == Verdict.WARN || onV == Verdict.BAD) notes += "the ECU's driver or its ground drops ${fmt(r.onVoltage, "V")} while open"
        verdict = worse(verdict, onV)
        val spikeV = when {
            r.spike >= 30 -> Verdict.GOOD
            r.spike >= 20 -> Verdict.WARN
            else -> Verdict.BAD
        }
        lines += CheckLine("Switch-off spike", fmt(r.spike, "V") + ", clamped for " + fmt(r.clampTime, "s", 2), spikeV)
        if (spikeV != Verdict.GOOD) notes += if (r.spike < r.supply + 5) "no switch-off spike: the coil carries no current (an open winding)" else "weak switch-off spike: shorted turns in the coil"
        verdict = worse(verdict, spikeV)
        lines += CheckLine(
            "Needle closing",
            r.closing?.let { "bump ${fmt(it, "s", 2)} after the switch-off" } ?: "no bump seen (a sticking needle, or a driver that hides it)",
            if (r.closing != null) Verdict.GOOD else Verdict.INFO,
        )
        verdict = worse(verdict, supplyV)
        val summary = if (notes.isEmpty()) {
            "Injector switches cleanly: ${fmt(r.pulseWidth, "s")} pulse, ${fmt(r.spike, "V", 2)} spike."
        } else {
            notes.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
        }
        return CheckResult(summary, verdict, lines)
    }

    /** An injector's control wire at [t] for the demo and the tests: switch-on at t = 0, every [period]. */
    fun injectorSignal(t: Double, period: Double = 0.15, weak: Boolean = false): Double {
        var x = t % period
        if (x < 0) x += period
        val pw = 2.8e-3
        return when {
            x < pw -> 0.2 + 0.25 * (1 - exp(-x / 0.8e-3))
            weak -> {
                // Shorted turns: little energy, a low unclamped spike.
                val y = x - pw
                14.0 + 10.0 * exp(-y / 0.05e-3) * (1 - exp(-y / 0.01e-3)) / 0.75
            }
            else -> {
                val y = x - pw
                val spike = if (y < 0.18e-3) 62.0 else 14.0 + 48.0 * exp(-(y - 0.18e-3) / 0.06e-3)
                val bump = 1.2 * exp(-((y - 0.9e-3) / 0.12e-3).let { it * it })
                spike + bump
            }
        }
    }

    data class Lambda(
        val low: Double,
        val high: Double,
        val mean: Double,
        /** Rich-lean swings per second (full cycles). */
        val rate: Double,
        val switches: Int,
        /** Median lean-to-rich time from 0.3 to 0.6 V, null when there was none. */
        val rise: Double?,
        /** Median rich-to-lean time from 0.6 to 0.3 V. */
        val fall: Double?,
        val duration: Double,
    )

    fun lambdaStats(v: FloatArray?, dt: Double): Lambda? {
        if (v == null || v.size < 64 || dt <= 0) return null
        val duration = v.size * dt
        val s = CarChecks.smooth(v, (5e-3 / dt).roundToInt().coerceIn(1, 64))
        val low = quantile(s, 0.02)
        val high = quantile(s, 0.98)
        val mean = s.average()
        // Swings through 0.45 V with hysteresis; times between 0.3 and 0.6 V around each.
        var state = if (s[0] > 0.45) 1 else -1
        var switches = 0
        var last03 = -1
        var last06 = -1
        val rises = ArrayList<Double>()
        val falls = ArrayList<Double>()
        for (i in 1 until s.size) {
            if (s[i - 1] < 0.3 && s[i] >= 0.3) last03 = i
            if (s[i - 1] > 0.6 && s[i] <= 0.6) last06 = i
            if (state < 0 && s[i] > 0.55) {
                state = 1
                switches++
                // Rising: from the last 0.3 V crossing to the coming 0.6 V crossing.
                if (last03 >= 0) {
                    var k = i
                    while (k < s.size && s[k] < 0.6) k++
                    if (k < s.size) rises += (at(s, k, 0.6) - at(s, last03, 0.3)) * dt
                }
            } else if (state > 0 && s[i] < 0.35) {
                state = -1
                switches++
                if (last06 >= 0) {
                    var k = i
                    while (k < s.size && s[k] > 0.3) k++
                    if (k < s.size) falls += (at(s, k, 0.3) - at(s, last06, 0.6)) * dt
                }
            }
        }
        fun med(l: List<Double>) = if (l.isEmpty()) null else l.sorted()[l.size / 2]
        return Lambda(low, high, mean, switches / 2.0 / duration, switches, med(rises), med(falls), duration)
    }

    fun lambda(v: FloatArray?, dt: Double): CheckResult {
        val r = lambdaStats(v, dt) ?: return waiting("Waiting for the sensor signal.")
        if (r.duration < 2.0) return waiting("Needs a few seconds on screen: use 500 ms/div or slower.")
        val lines = ArrayList<CheckLine>()
        val notes = ArrayList<String>()
        var verdict = Verdict.GOOD
        if (r.switches < 2) {
            lines += CheckLine("Level", fmt(r.mean, "V"))
            val text = when {
                r.high < 0.3 -> "Stuck lean (below 0.3 V): a cold sensor, the engine not yet in closed loop, an air leak or a dead sensor. Warm it at 2000 rpm for two minutes."
                r.low > 0.6 -> "Stuck rich (above 0.6 V): too much fuel (a leaking injector, high fuel pressure) or a contaminated sensor."
                else -> "Not switching: the engine may not be in closed loop yet, or the sensor is dead."
            }
            return CheckResult(text, Verdict.WARN, lines)
        }
        val hiV = if (r.high >= 0.8) Verdict.GOOD else Verdict.WARN
        lines += CheckLine("Rich peaks", fmt(r.high, "V"), hiV)
        if (hiV == Verdict.WARN) notes += "does not reach 0.8 V on the rich side (an aging sensor, or an exhaust leak before it)"
        val loV = when {
            r.low < -0.05 -> Verdict.BAD
            r.low <= 0.175 -> Verdict.GOOD
            else -> Verdict.WARN
        }
        lines += CheckLine("Lean dips", fmt(r.low, "V"), loV)
        if (loV == Verdict.WARN) notes += "does not drop below 0.175 V on the lean side (an aging sensor)"
        if (loV == Verdict.BAD) notes += "goes negative: a bad ground on the sensor's signal"
        lines += CheckLine("Mean", fmt(r.mean, "V") + if (r.mean > 0.55) " (rich bias)" else if (r.mean < 0.35) " (lean bias)" else "")
        val rateV = if (r.rate >= 0.5) Verdict.GOOD else Verdict.WARN
        lines += CheckLine("Switching", "%.2f per second (%d swings in %s)".format(r.rate, r.switches, fmt(r.duration, "s", 2)), rateV)
        if (rateV == Verdict.WARN) notes += "switches slowly (a lazy sensor)"
        r.rise?.let {
            val rv = when {
                it < 0.1 -> Verdict.GOOD
                it < 0.3 -> Verdict.WARN
                else -> Verdict.BAD
            }
            lines += CheckLine("Lean → rich (0.3–0.6 V)", fmt(it, "s", 2) + ", good below 100 ms", rv)
            if (rv != Verdict.GOOD) notes += "slow lean-to-rich response"
            verdict = worse(verdict, rv)
        }
        r.fall?.let {
            val fv = if (it < 0.3) Verdict.GOOD else Verdict.WARN
            lines += CheckLine("Rich → lean (0.6–0.3 V)", fmt(it, "s", 2) + ", good below 300 ms", fv)
            if (fv != Verdict.GOOD) notes += "slow rich-to-lean response"
            verdict = worse(verdict, fv)
        }
        for (x in listOf(hiV, loV, rateV)) verdict = worse(verdict, x)
        val summary = if (notes.isEmpty()) "Lambda sensor switches fully and quickly." else notes.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
        return CheckResult(summary, verdict, lines)
    }

    /** A narrowband lambda sensor at [t] for the demo and the tests; [lazy] is a worn one. */
    fun lambdaSignal(t: Double, lazy: Boolean = false): Double {
        val period = if (lazy) 3.2 else 1.1
        val rich = if (lazy) 0.68 else 0.82
        val lean = if (lazy) 0.24 else 0.1
        val tr = if (lazy) 0.18 else 0.025
        val tf = if (lazy) 0.3 else 0.045
        var x = t % period
        if (x < 0) x += period
        val h = period / 2
        return if (x < h) {
            lean + (rich - lean) * (1 - exp(-x / tr))
        } else {
            rich - (rich - lean) * (1 - exp(-(x - h) / tf))
        } + 0.01 * kotlin.math.sin(2 * PI * 27 * t)
    }
}
