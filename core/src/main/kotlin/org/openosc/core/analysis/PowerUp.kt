package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How one or two supply rails come up when a board is switched on, from a single capture:
 * the 10–90 % rise time, whether the rise is monotonic (a dip while rising resets or confuses
 * chips whose power-on reset fires halfway), the overshoot and the time to settle within 2 %,
 * the level the rail started from (a rail that had not discharged may not reset a chip), and
 * with two rails the order and the delay between them.
 */
object PowerUp {
    data class Rail(
        /** Level before the rise (V). */
        val start: Double,
        /** Level at the end of the record (V). */
        val final: Double,
        /** Time of the 10 % and 90 % crossings, relative to the trigger (s). */
        val t10: Double,
        val t90: Double,
        /** Largest fall below the highest level reached so far, between 10 and 90 % (V). */
        val dip: Double,
        /** The level at which the largest dip started (V), when there is one. */
        val dipLevel: Double?,
        /** Peak above the final level, as a percentage of the step. */
        val overshootPct: Double,
        /** From the 10 % crossing until it stays within 2 % (s); null: not settled in the record. */
        val settle: Double?,
        /** Whether the dip is large enough to matter. */
        val monotonic: Boolean,
    ) {
        val step get() = final - start
        val riseTime get() = t90 - t10
    }

    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)

    private fun median(v: FloatArray, from: Int, to: Int): Double {
        val s = v.copyOfRange(from.coerceIn(0, v.size), to.coerceIn(from, v.size)).also { it.sort() }
        return if (s.isEmpty()) Double.NaN else s[s.size / 2].toDouble()
    }

    /** "3.3/1.8", "3.3, 1.8" or "5": the nominal level of CH1 and CH2. Empty or unreadable parts are null. */
    fun parseRails(text: String): List<Double?> =
        text.split('/', ',', ';', ' ').filter { it.isNotBlank() }.take(2).map { Units.parse(it)?.takeIf { v -> v > 0 } }

    /** The rail's rise in [v] (samples [dt] apart, the first at [t0]), or null when it does not rise. */
    fun rail(v: FloatArray?, t0: Double, dt: Double): Rail? {
        if (v == null || v.size < 50 || dt <= 0) return null
        val n = v.size
        val head = (n / 20).coerceAtLeast(5)
        val tail = (n / 10).coerceAtLeast(5)
        val start = median(v, 0, head)
        val final = median(v, n - tail, n)
        var mean = 0.0
        for (i in 0 until head) mean += v[i]
        mean /= head
        var sq = 0.0
        for (i in 0 until head) sq += (v[i] - mean) * (v[i] - mean)
        // Noise at the end from sample-to-sample steps, so a rail still climbing does not count as noise.
        var tailSq = 0.0
        for (i in n - tail + 1 until n) tailSq += (v[i] - v[i - 1]).toDouble().let { it * it }
        val sigma = sqrt(max(sq / head, tailSq / (2 * (tail - 1))))
        // The ADC's step: a sample one code away from the final level is not unsettled.
        val levels = v.copyOfRange(n - tail, n).also { it.sort() }
        var lsb = 0.0
        for (i in 1 until levels.size) {
            val d = (levels[i] - levels[i - 1]).toDouble()
            if (d > 1e-6 && (lsb == 0.0 || d < lsb)) lsb = d
        }
        val step = final - start
        if (step < max(0.1, 8 * sigma)) return null
        // A short moving average, so noise does not count as a dip or an early crossing.
        val w = (n / 1000).coerceIn(1, 16)
        val s = DoubleArray(n)
        var acc = 0.0
        for (i in 0 until n) {
            acc += v[i]
            if (i >= w) acc -= v[i - w]
            s[i] = acc / minOf(i + 1, w)
        }
        // The smoothed trace lags w/2 samples behind.
        val lag = (w - 1) / 2.0
        fun cross(level: Double, from: Int): Double? {
            for (i in max(from, 1) until n) {
                if (s[i - 1] < level && s[i] >= level) {
                    val f = (level - s[i - 1]) / (s[i] - s[i - 1])
                    return i - 1 + f
                }
            }
            return null
        }
        val l10 = start + 0.1 * step
        val l90 = start + 0.9 * step
        val i10 = cross(l10, 1) ?: return null
        val i90 = cross(l90, i10.toInt()) ?: return null
        fun time(idx: Double) = t0 + (idx - lag) * dt
        // Monotonic between the 10 and 90 % crossings.
        var top = s[i10.toInt()]
        var dip = 0.0
        var dipLevel: Double? = null
        for (i in i10.toInt()..i90.toInt().coerceAtMost(n - 1)) {
            if (s[i] > top) top = s[i]
            if (top - s[i] > dip) {
                dip = top - s[i]
                dipLevel = top
            }
        }
        val dipLimit = maxOf(0.05 * step, 4 * sigma, 2 * lsb)
        var peak = final
        for (i in i10.toInt() until n) if (s[i] > peak) peak = s[i]
        val band = maxOf(0.02 * step, 3 * sigma, 1.5 * lsb)
        var last = -1
        for (i in i10.toInt() until n) if (abs(s[i] - final) > band) last = i
        val settle = when {
            last < 0 -> time(i90) - time(i10)
            last >= n - tail -> null
            else -> time(last + 1.0) - time(i10)
        }
        return Rail(
            start = start,
            final = final,
            t10 = time(i10),
            t90 = time(i90),
            dip = dip,
            dipLevel = if (dip > dipLimit) dipLevel else null,
            overshootPct = ((peak - final) / step * 100).coerceAtLeast(0.0),
            settle = settle,
            monotonic = dip <= dipLimit,
        )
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

    /**
     * The verdict on a capture of CH1 ([a]) and CH2 ([b], may be null), with the rails' nominal
     * levels when known.
     */
    fun check(a: FloatArray?, b: FloatArray?, t0: Double, dt: Double, nominal: List<Double?> = emptyList()): CheckResult {
        val rails = listOf(rail(a, t0, dt), rail(b, t0, dt))
        if (rails.all { it == null }) {
            return CheckResult(
                "No rail rises in this capture: check the probes, or change the time base (the whole rise should fit) and re-arm.",
                Verdict.WARN,
                emptyList(),
            )
        }
        val lines = mutableListOf<CheckLine>()
        var verdict = Verdict.GOOD
        val problems = mutableListOf<String>()
        for ((k, r) in rails.withIndex()) {
            val ch = "CH${k + 1}"
            if (r == null) {
                if (k == 1 && b != null) lines += CheckLine(ch, "no rise in the capture")
                continue
            }
            val nom = nominal.getOrNull(k)
            val levelVerdict = if (nom == null) {
                Verdict.INFO
            } else {
                val dev = abs(r.final - nom) / nom
                when {
                    dev <= 0.05 -> Verdict.GOOD
                    dev <= 0.10 -> Verdict.WARN
                    else -> Verdict.BAD
                }
            }
            lines += CheckLine("$ch level", "${fmt(r.start, "V")} → ${fmt(r.final, "V")}", levelVerdict)
            if (levelVerdict == Verdict.BAD || levelVerdict == Verdict.WARN) {
                problems += "$ch ends at ${fmt(r.final, "V")} instead of ${fmt(nom, "V")}"
            }
            verdict = worse(verdict, levelVerdict)
            // A rail that had not discharged: a power-on reset needs a start near 0 V.
            if (r.start > 0.1 && r.start > 0.05 * r.final) {
                lines += CheckLine("$ch started from", fmt(r.start, "V"), Verdict.WARN)
                problems += "$ch started from ${fmt(r.start, "V")}, so a chip's power-on reset may not fire (wait longer between power cycles, or the rail needs a bleeder)"
                verdict = worse(verdict, Verdict.WARN)
            }
            val slow = r.riseTime > 0.05
            lines += CheckLine("$ch rise 10–90 %", fmt(r.riseTime, "s"), if (slow) Verdict.WARN else Verdict.INFO)
            if (slow) {
                problems += "$ch rises slowly (${fmt(r.riseTime, "s")}): some chips' power-on reset needs a faster ramp"
                verdict = worse(verdict, Verdict.WARN)
            }
            if (r.monotonic) {
                lines += CheckLine("$ch monotonic", "yes", Verdict.GOOD)
            } else {
                lines += CheckLine("$ch monotonic", "no: falls ${fmt(r.dip, "V")} at ${fmt(r.dipLevel, "V")}", Verdict.BAD)
                problems += "$ch falls back ${fmt(r.dip, "V")} while rising (at ${fmt(r.dipLevel, "V")}): a load that switches on too early, or a supply that cannot deliver the inrush; chips may reset or start badly"
                verdict = worse(verdict, Verdict.BAD)
            }
            val overVerdict = when {
                r.overshootPct > 20 -> Verdict.BAD
                r.overshootPct > 10 -> Verdict.WARN
                else -> Verdict.GOOD
            }
            lines += CheckLine("$ch overshoot", "%.1f %%".format(r.overshootPct), overVerdict)
            if (overVerdict != Verdict.GOOD) {
                problems += "$ch overshoots by %.0f %% (to %s): the regulator rings; check its output capacitor and its ESR".format(
                    r.overshootPct, fmt(r.final + r.step * r.overshootPct / 100, "V"),
                )
                verdict = worse(verdict, overVerdict)
            }
            lines += CheckLine("$ch settles (±2 %)", r.settle?.let { fmt(it, "s") } ?: "not in the record", if (r.settle == null) Verdict.WARN else Verdict.INFO)
            if (r.settle == null) {
                problems += "$ch has not settled by the end of the record: use a slower time base"
                verdict = worse(verdict, Verdict.WARN)
            }
        }
        val r1 = rails[0]
        val r2 = rails[1]
        var order: String? = null
        if (r1 != null && r2 != null) {
            val (first, second) = if (r1.t10 <= r2.t10) (r1 to "CH1") to (r2 to "CH2") else (r2 to "CH2") to (r1 to "CH1")
            val delay = second.first.t10 - first.first.t10
            lines += CheckLine("Order", "${first.second} first, ${second.second} ${fmt(delay, "s")} later")
            val gap = second.first.t10 - first.first.t90
            lines += CheckLine(
                "${second.second} starts",
                if (gap >= 0) "${fmt(gap, "s")} after ${first.second} is up" else "${fmt(-gap, "s")} before ${first.second} is up",
            )
            order = "${first.second} comes up first and ${second.second} follows ${fmt(delay, "s")} later" +
                if (gap < 0) ", before ${first.second} has finished rising" else ""
        }
        val summary = if (problems.isEmpty()) {
            val rise = rails.filterNotNull().joinToString(" and ") { r -> fmt(r.riseTime, "s") }
            "Clean start: monotonic rise in $rise, no overshoot to speak of" + (order?.let { "; $it." } ?: ".")
        } else {
            problems.joinToString(". ") + "." + (order?.let { " $it." } ?: "")
        }
        return CheckResult(summary, verdict, lines)
    }

    /**
     * A demo board for the check (time [t] from the trigger, s): CH1 a 3.3 V rail with a 1 ms
     * soft-start, CH2 a 1.8 V rail that a power-good signal starts 2 ms after CH1 is up.
     * DIP: a load on CH1 switches on halfway up and pulls it down. OVER: CH2's regulator rings.
     */
    fun demoRail(kind: String, ch: Int, t: Double): Double {
        fun smooth(x: Double) = when {
            x <= 0 -> 0.0
            x >= 1 -> 1.0
            else -> x * x * (3 - 2 * x)
        }
        return if (ch == 1) {
            // Crosses about 1 V (30 %) at t = 0.
            val ts = t + 0.39e-3
            var v = 3.3 * smooth(ts / 1e-3)
            if (kind == "DIP") {
                // A load switches on at 2 V and the soft-start needs 0.3 ms to recover.
                val on = 0.18e-3
                if (t > on) v -= 0.6 * exp(-(t - on) / 0.15e-3) * smooth((t - on) / 0.02e-3)
            }
            v
        } else {
            val ts = t - 2.6e-3
            if (ts <= 0) return 0.0
            if (kind == "OVER") {
                // A second-order step: 25 % overshoot, ringing at 5 kHz.
                val zeta = 0.4
                val wd = 2 * PI * 5e3
                val wn = wd / sqrt(1 - zeta * zeta)
                val a = zeta * wn
                1.8 * (1 - exp(-a * ts) * (cos(wd * ts) + a / wd * sin(wd * ts)))
            } else {
                1.8 * smooth(ts / 0.5e-3)
            }
        }
    }
}
