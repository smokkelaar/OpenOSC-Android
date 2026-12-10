package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * I²C bus health from one line (SDA or SCL): the rise time between 30 and 70 % of the supply,
 * which the pull-up resistor and the bus capacitance set (tr = 0.8473·R·C), against the
 * limits of each bus mode; the fall time; and the low level. With the pull-up entered it gives
 * the bus capacitance and the range of pull-ups that work for each mode.
 */
object I2cBus {
    enum class Mode(val label: String, val maxRate: Double, val maxRise: Double, val sinkCurrent: Double, val maxCapacitance: Double) {
        STANDARD("Standard (100 kHz)", 100e3, 1000e-9, 3e-3, 400e-12),
        FAST("Fast (400 kHz)", 400e3, 300e-9, 3e-3, 400e-12),
        FAST_PLUS("Fast-mode Plus (1 MHz)", 1e6, 120e-9, 20e-3, 550e-12),
    }

    /** tr between 30 % and 70 % of an RC rise: ln(0.7/0.3) = 0.8473 time constants. */
    const val RISE_FACTOR = 0.8473

    data class Result(
        val high: Double,
        val low: Double,
        val rise: Double?,
        val fall: Double?,
        val edges: Int,
        /** The clock rate when the line is a clock (SCL), else null. */
        val rate: Double?,
    )

    private fun quantile(sorted: FloatArray, p: Double) = sorted[((sorted.size - 1) * p).roundToInt()].toDouble()

    private fun at(v: FloatArray, i: Int, level: Double): Double {
        val a = v[i - 1]
        val b = v[i]
        return if (a == b) i.toDouble() else i - 1 + ((level - a) / (b - a)).coerceIn(0.0, 1.0)
    }

    /** [vdd] sets the 30 and 70 % levels; without it the line's own high level does. */
    fun analyze(v: FloatArray?, dt: Double, vdd: Double? = null): Result? {
        if (v == null || v.size < 32 || dt <= 0) return null
        val sorted = v.copyOf().also { it.sort() }
        val high = quantile(sorted, 0.97)
        val low = quantile(sorted, 0.03)
        if (high < 0.8) return null
        val ref = vdd ?: high
        val lo = 0.3 * ref
        val hi = 0.7 * ref
        val rises = ArrayList<Double>()
        val falls = ArrayList<Double>()
        val risingAt = ArrayList<Double>()
        var last30 = -1.0
        var last70 = -1.0
        var state = if (v[0] > 0.5 * ref) 1 else -1
        for (i in 1 until v.size) {
            if (v[i - 1] < lo && v[i] >= lo) last30 = at(v, i, lo)
            if (v[i - 1] > hi && v[i] <= hi) last70 = at(v, i, hi)
            if (state < 0 && v[i - 1] < hi && v[i] >= hi) {
                state = 1
                val t70 = at(v, i, hi)
                if (last30 >= 0) rises += (t70 - last30) * dt
                risingAt += t70
            } else if (state > 0 && v[i - 1] > lo && v[i] <= lo) {
                state = -1
                val t30 = at(v, i, lo)
                if (last70 >= 0) falls += (t30 - last70) * dt
            }
        }
        fun med(l: List<Double>) = if (l.isEmpty()) null else l.sorted()[l.size / 2]
        // A clock: the rising edges come at one interval (within 10 %).
        var rate: Double? = null
        if (risingAt.size >= 4) {
            val gaps = risingAt.zipWithNext { a, b -> b - a }.sorted()
            val m = gaps[gaps.size / 2]
            if (gaps.count { kotlin.math.abs(it - m) < 0.1 * m } >= 0.8 * gaps.size) rate = 1 / (m * dt)
        }
        return Result(high, low, med(rises), med(falls), rises.size + falls.size, rate)
    }

    /** The bus capacitance from the rise time and the pull-up. */
    fun capacitance(rise: Double, pullUp: Double) = rise / (RISE_FACTOR * pullUp)

    /** The pull-up range for [mode] on a bus of [capacitance] at [vdd]: the sink current sets the lowest, the rise time the highest. */
    fun pullUpRange(mode: Mode, capacitance: Double, vdd: Double): Pair<Double, Double> {
        val volMax = if (vdd > 2) 0.4 else 0.2 * vdd
        return (vdd - volMax) / mode.sinkCurrent to mode.maxRise / (RISE_FACTOR * capacitance)
    }

    fun check(v: FloatArray?, dt: Double, pullUp: Double?, vdd: Double? = null): CheckResult {
        val r = analyze(v, dt, vdd)
            ?: return CheckResult(
                if (v != null && v.isNotEmpty() && v.max() < 0.8) "The line is low: a device holds the bus (reset it), or no pull-up and no supply." else "Waiting for the bus.",
                if (v != null && v.isNotEmpty() && v.max() < 0.8) Verdict.BAD else Verdict.INFO,
                emptyList(),
            )
        val lines = ArrayList<CheckLine>()
        val notes = ArrayList<String>()
        var verdict = Verdict.GOOD
        val supply = vdd ?: r.high
        val reaches = vdd == null || r.high >= 0.9 * vdd
        lines += CheckLine("High level", Units.format(r.high, "V", 3) + if (vdd != null) " of ${Units.format(vdd, "V", 2)}" else "", if (reaches) Verdict.GOOD else Verdict.BAD)
        if (!reaches) notes += "the line does not reach the supply before it is pulled low again: far too slow"
        val volMax = if (supply > 2) 0.4 else 0.2 * supply
        val lowV = if (r.low <= volMax) Verdict.GOOD else Verdict.WARN
        lines += CheckLine("Low level", Units.format(r.low, "V", 3) + " (at most ${Units.format(volMax, "V", 2)})", lowV)
        if (lowV != Verdict.GOOD) notes += "the low level is high: pull-ups too strong for the drivers, or a ground offset"
        if (r.edges == 0 || r.rise == null) {
            lines += CheckLine("Edges", "none")
            return CheckResult("No traffic on screen: start a transfer (the line idles high).", Verdict.INFO, lines)
        }
        r.rate?.let { lines += CheckLine("Clock", Units.format(it, "Hz", 3)) }
        // The mode in use: from the clock, else the fastest one the edges allow.
        val mode = r.rate?.let { f -> Mode.entries.firstOrNull { f <= it.maxRate * 1.05 } ?: Mode.FAST_PLUS }
        val tr = r.rise
        val fits = Mode.entries.filter { tr <= it.maxRise }
        val riseV = when {
            mode != null && tr <= mode.maxRise -> Verdict.GOOD
            mode != null && tr <= mode.maxRise * 1.3 -> Verdict.WARN
            mode != null -> Verdict.BAD
            fits.isEmpty() -> Verdict.BAD
            else -> Verdict.GOOD
        }
        lines += CheckLine(
            "Rise time (30–70 %)",
            Units.format(tr, "s", 3) + (mode?.let { " (at most ${Units.format(it.maxRise, "s", 2)} for ${it.label})" } ?: ""),
            riseV,
        )
        lines += CheckLine("Fast enough for", if (fits.isEmpty()) "no mode (above 1 µs)" else fits.joinToString(", ") { it.label })
        if (riseV != Verdict.GOOD) notes += "slow rising edges: a lower pull-up or less bus capacitance"
        verdict = if (riseV == Verdict.BAD || !reaches) Verdict.BAD else if (riseV == Verdict.WARN || lowV == Verdict.WARN) Verdict.WARN else Verdict.GOOD
        r.fall?.let { tf ->
            val fv = if (tf <= 300e-9) Verdict.GOOD else Verdict.WARN
            lines += CheckLine("Fall time (70–30 %)", Units.format(tf, "s", 3) + " (at most 300 ns)", fv)
            if (fv != Verdict.GOOD) {
                notes += "slow falling edges: a weak driver"
                if (verdict == Verdict.GOOD) verdict = Verdict.WARN
            }
        }
        if (pullUp != null && pullUp > 0) {
            val c = capacitance(tr, pullUp)
            val m = mode ?: fits.lastOrNull() ?: Mode.STANDARD
            val cv = if (c <= m.maxCapacitance) Verdict.GOOD else Verdict.WARN
            lines += CheckLine("Bus capacitance", Units.format(c, "F", 3) + " with ${Units.format(pullUp, "Ω", 3)} (at most ${Units.format(m.maxCapacitance, "F", 2)})", cv)
            for (md in Mode.entries) {
                val (rmin, rmax) = pullUpRange(md, c, supply)
                lines += CheckLine(
                    "Pull-up for ${md.label}",
                    if (rmax < rmin) "none works: too much capacitance" else "${Units.format(rmin, "Ω", 2)} to ${Units.format(rmax, "Ω", 2)}",
                    if (md == m) (if (pullUp in rmin..rmax) Verdict.GOOD else Verdict.WARN) else Verdict.INFO,
                )
            }
        } else {
            lines += CheckLine("Bus capacitance", "enter the pull-up resistor to get it and the right pull-up range")
        }
        val summary = if (notes.isEmpty()) {
            "Clean I²C edges" + (mode?.let { " for ${it.label}" } ?: "") + "."
        } else {
            notes.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
        }
        return CheckResult(summary, verdict, lines)
    }

    /** An SCL line at [rate] with pull-up [pullUp] on [capacitance] for the demo and the tests (3.3 V). */
    fun clockSignal(t: Double, rate: Double, pullUp: Double, capacitance: Double = 200e-12, vdd: Double = 3.3): Double {
        val period = 1 / rate
        var x = t % period
        if (x < 0) x += period
        val half = period / 2
        val tauUp = pullUp * capacitance
        // Driven low hard (about 30 Ω), released to rise through the pull-up.
        val low = vdd * 30 / (30 + pullUp)
        return if (x < half) {
            // Rising from where the low phase left it.
            low + (vdd - low) * (1 - exp(-x / tauUp))
        } else {
            val start = low + (vdd - low) * (1 - exp(-half / tauUp))
            low + (start - low) * exp(-(x - half) / (30 * capacitance))
        }
    }
}
