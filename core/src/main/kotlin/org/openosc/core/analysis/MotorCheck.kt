package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A brushless motor (drone, RC, e-bike, fan) spun by hand or by a drill, off its controller:
 * CH1 on phase A and CH2 on phase B, both grounds on phase C. The two line voltages and their
 * difference (A–B) give all three line voltages of the back-EMF. From them: the electrical
 * frequency, the rpm (with the magnet poles), the KV (rpm per volt of line-to-line peak, the RC
 * convention) and whether the three windings are balanced: a shorted turn or a weak magnet
 * makes the line voltages of its phase lower, and the phase with the lowest pair is named.
 */
object MotorCheck {
    data class Result(
        /** Electrical frequency (Hz). */
        val frequency: Double,
        /** Line-to-line peaks (V) of A–C, B–C and A–B. */
        val peaks: DoubleArray,
        /** Phase of B–C after A–C (degrees, about ±60 for a healthy motor). */
        val phase: Double,
        /** Largest deviation of a line voltage from their mean, in %. */
        val imbalance: Double,
        /** Distortion of A–C: low for a sine (PMSM) motor, higher for a trapezoidal BLDC. */
        val thd: Double,
        /** The cycles' frequency spread (a hand spin slows down), in %. */
        val speedSpread: Double,
        val clipped: Boolean,
        val cycles: Int,
    ) {
        val peak get() = peaks.average()
    }

    private val LINES = listOf("A–C", "B–C", "A–B")

    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)

    /** Interpolated rising crossings of the mean, with hysteresis. */
    private fun crossings(v: DoubleArray): List<Double> {
        val mean = v.average()
        var span = 0.0
        for (x in v) span = maxOf(span, abs(x - mean))
        if (span <= 0) return emptyList()
        val hy = 0.15 * span
        val out = ArrayList<Double>()
        var armed = false
        for (i in 1 until v.size) {
            val a = v[i - 1] - mean
            val b = v[i] - mean
            if (b < -hy) armed = true
            if (armed && a < 0 && b >= 0) {
                out += i - 1 + (-a / (b - a))
                armed = false
            }
        }
        return out
    }

    /** The smallest step between sample values: the ADC's step. */
    private fun lsb(v: FloatArray): Double {
        val s = v.copyOf().also { it.sort() }
        var q = 0.0
        for (i in 1 until s.size) {
            val d = (s[i] - s[i - 1]).toDouble()
            if (d > 1e-7 && (q == 0.0 || d < q)) q = d
        }
        return q
    }

    private fun clipped(v: FloatArray): Boolean {
        var hi = -Float.MAX_VALUE
        var lo = Float.MAX_VALUE
        for (x in v) {
            hi = maxOf(hi, x)
            lo = minOf(lo, x)
        }
        if (hi <= lo) return false
        var atHi = 0
        var atLo = 0
        for (x in v) {
            if (x == hi) atHi++
            if (x == lo) atLo++
        }
        // A sine stays within one or two ADC steps of its top for a share of each cycle that
        // follows from its size; a clipped one stays there much longer.
        val amp = (hi - lo) / 2.0
        val q = lsb(v)
        val expected = if (q > 0) kotlin.math.acos((1 - 1.5 * q / amp).coerceIn(-1.0, 1.0)) / PI else 0.0
        val limit = (2 * expected + 0.01) * v.size
        return atHi > limit || atLo > limit
    }

    fun analyze(a: FloatArray?, b: FloatArray?, dt: Double): Result? {
        if (a == null || b == null || a.size != b.size || a.size < 100 || dt <= 0) return null
        val n = a.size
        val lines = arrayOf(
            DoubleArray(n) { a[it].toDouble() },
            DoubleArray(n) { b[it].toDouble() },
            DoubleArray(n) { (a[it] - b[it]).toDouble() },
        )
        val cross = crossings(lines[0])
        if (cross.size < 3) return null
        val cycles = cross.size - 1
        val period = (cross.last() - cross.first()) / cycles
        val f = 1 / (period * dt)
        val periods = cross.zipWithNext { x, y -> y - x }
        val pm = periods.average()
        val speedSpread = (periods.max() - periods.min()) / pm * 100
        val start = cross.first().toInt() + 1
        val end = cross.last().toInt().coerceAtMost(n - 1)
        val len = end - start
        if (len < 20) return null
        val w = 2 * PI / period
        fun harmonic(v: DoubleArray, h: Int): Pair<Double, Double> {
            var dc = 0.0
            for (i in start until end) dc += v[i]
            dc /= len
            var re = 0.0
            var im = 0.0
            for (i in start until end) {
                val x = v[i] - dc
                re += x * cos(h * w * (i - start))
                im += x * sin(h * w * (i - start))
            }
            return 2 * sqrt(re * re + im * im) / len to atan2(im, re)
        }
        val peaks = DoubleArray(3) { k ->
            // The waveform's own peak, from robust extremes over whole cycles.
            val s = lines[k].copyOfRange(start, end).also { it.sort() }
            (s[(s.size * 0.995).toInt().coerceAtMost(s.size - 1)] - s[(s.size * 0.005).toInt()]) / 2
        }
        val (fa, pa) = harmonic(lines[0], 1)
        // Noise crosses its mean too: a back-EMF is mostly its fundamental, and several ADC steps tall.
        if (fa < 0.5 * peaks[0] || peaks[0] < 3 * lsb(a)) return null
        val (_, pb) = harmonic(lines[1], 1)
        var dphi = Math.toDegrees(pb - pa)
        while (dphi > 180) dphi -= 360
        while (dphi < -180) dphi += 360
        // The DFT's angle is 90° minus the sine's phase, so this difference is B–C's lag after A–C.
        val phase = dphi
        var hsum = 0.0
        for (h in 2..15) {
            if (h * w >= PI) break
            val (ah, _) = harmonic(lines[0], h)
            hsum += ah * ah
        }
        val thd = if (fa > 0) sqrt(hsum) / fa * 100 else 0.0
        val mean = peaks.average()
        val imbalance = peaks.maxOf { abs(it - mean) } / mean * 100
        return Result(f, peaks, phase, imbalance, thd, speedSpread, clipped(a) || clipped(b), cycles)
    }

    fun check(a: FloatArray?, b: FloatArray?, dt: Double, poles: Int?): CheckResult {
        val r = analyze(a, b, dt) ?: return CheckResult(
            "Spin the motor: waiting for a few cycles of back-EMF on both channels (a slower time base shows more).",
            Verdict.INFO, emptyList(),
        )
        val lines = mutableListOf<CheckLine>()
        var verdict = Verdict.GOOD
        lines += CheckLine("Electrical", "${fmt(r.frequency, "Hz", 4)} (${r.cycles} cycles)")
        val rpm = poles?.takeIf { it >= 2 && it % 2 == 0 }?.let { 60 * r.frequency / (it / 2) }
        if (rpm != null) {
            lines += CheckLine("Speed", "%.0f rpm".format(rpm))
            lines += CheckLine("KV", "%.0f rpm/V (Ke %.2f V/krpm)".format(rpm / r.peak, r.peak / rpm * 1000))
        } else {
            lines += CheckLine("KV", "enter the magnet poles (an even number, such as 14)")
        }
        for (k in 0..2) lines += CheckLine("Line ${LINES[k]}", fmt(r.peaks[k], "V") + " peak")
        val balance = when {
            r.imbalance <= 3 -> Verdict.GOOD
            r.imbalance <= 10 -> Verdict.WARN
            else -> Verdict.BAD
        }
        lines += CheckLine("Balance", "%.1f %% largest deviation".format(r.imbalance), balance)
        val phaseOk = abs(abs(r.phase) - 60) <= 8
        lines += CheckLine("B–C after A–C", "%+.1f° (60° for a healthy motor)".format(r.phase), if (phaseOk) Verdict.GOOD else Verdict.WARN)
        lines += CheckLine(
            "Shape",
            "%.1f %% distortion: %s".format(
                r.thd,
                when {
                    r.thd < 3 -> "sinusoidal (PMSM-like)"
                    r.thd < 10 -> "slightly trapezoidal"
                    else -> "trapezoidal (BLDC)"
                },
            ),
        )
        if (r.speedSpread > 5) lines += CheckLine("Speed changed", "%.0f %% during the capture".format(r.speedSpread), Verdict.INFO)
        val problems = mutableListOf<String>()
        if (r.clipped) {
            problems += "the trace is clipped: raise V/div (or spin slower) for a true reading"
            verdict = Verdict.WARN
        }
        // Clipped peaks say nothing about the balance.
        if (balance != Verdict.GOOD && !r.clipped) {
            // The phase shared by the two lowest line voltages is the weak one.
            val order = (0..2).sortedBy { r.peaks[it] }
            val phases = listOf(setOf('A', 'C'), setOf('B', 'C'), setOf('A', 'B'))
            val weak = phases[order[0]].intersect(phases[order[1]]).firstOrNull()
            problems += "the windings are out of balance by %.0f %%%s: a shorted turn, a burnt winding or a weak magnet".format(
                r.imbalance, weak?.let { "; phase $it is weakest" } ?: "",
            )
            verdict = if (balance == Verdict.BAD) Verdict.BAD else if (verdict == Verdict.BAD) verdict else Verdict.WARN
        }
        if (!phaseOk && !r.clipped) {
            problems += "the line voltages are %.0f° apart instead of 60°: check the wiring (grounds on the same phase)".format(abs(r.phase))
            if (verdict == Verdict.GOOD) verdict = Verdict.WARN
        }
        val summary = if (problems.isEmpty()) {
            "Balanced windings" + (rpm?.let { ", %.0f rpm and KV %.0f".format(it, it / r.peak) } ?: "") + "."
        } else {
            problems.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
        }
        return CheckResult(summary, verdict, lines)
    }

    /**
     * The demo motor: 14 poles at 3000 rpm and KV 920, a slightly trapezoidal back-EMF. SHORT: a
     * shorted turn in phase A takes 15 % of its voltage. Returns the line voltage A–C ([ch] 1) or B–C (2).
     */
    fun demoLine(kind: String, ch: Int, t: Double): Double {
        val rpm = 3000.0
        val fe = rpm / 60 * 7
        val vll = rpm / 920
        val vph = vll / sqrt(3.0)
        fun phase(k: Int): Double {
            val th = 2 * PI * fe * t - k * 2 * PI / 3
            val amp = if (k == 0 && kind == "SHORT") 0.85 * vph else vph
            return amp * (sin(th) + 0.12 * sin(3 * th) + 0.04 * sin(5 * th))
        }
        val c = phase(2)
        return if (ch == 1) phase(0) - c else phase(1) - c
    }
}
