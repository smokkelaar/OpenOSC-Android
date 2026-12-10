package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A potentiometer or a position sensor swept by hand: a throttle position or pedal sensor, a
 * volume pot, a joystick, a servo's feedback pot. A worn track loses the wiper for a moment at
 * one spot (a dropout towards 0 V or the supply), or gets scratchy. With the scope rolling, the
 * pot goes slowly from end to end and back; every dropout is found with where in the travel it
 * happened, so the same spot shows up on every sweep.
 */
object PotSweep {
    data class Dropout(val time: Double, val position: Double, val depth: Double, val width: Double)

    data class Result(
        val min: Double,
        val max: Double,
        val dropouts: List<Dropout>,
        /** Rms of the track's noise around its smoothed course. */
        val noise: Double,
        /** Half sweeps: end to end in one direction. */
        val sweeps: Int,
    )

    fun analyze(samples: FloatArray?, dt: Double): Result? {
        if (samples == null || samples.size < 100 || dt <= 0) return null
        val n = samples.size
        val v = DoubleArray(n) { samples[it].toDouble() }
        // A running median follows the hand but not a dropout shorter than half its window.
        val half = max(3, (25e-3 / dt).roundToInt()).coerceAtMost(n / 8)
        val med = runningMedian(v, half)
        // The running median already ignores dropouts and spikes: its extremes are the ends.
        val lo = med.min()
        val hi = med.max()
        val range = hi - lo
        if (range < 0.1) return null
        val resid = DoubleArray(n) { v[it] - med[it] }
        val absRes = resid.map { abs(it) }.sorted()
        val sigma = 1.4826 * absRes[n / 2]
        var lsb = Double.MAX_VALUE
        val vs = v.sortedArray()
        for (i in 1 until n) {
            val g = vs[i] - vs[i - 1]
            if (g > 1e-6 && g < lsb) lsb = g
        }
        if (lsb == Double.MAX_VALUE) lsb = 0.0
        val limit = max(0.08 * range, max(6 * sigma, 3 * lsb))
        val drops = ArrayList<Dropout>()
        var i = half
        while (i < n - half) {
            if (abs(resid[i]) > limit) {
                var j = i
                var deepest = i
                while (j < n - half && abs(resid[j]) > limit / 2) {
                    if (abs(resid[j]) > abs(resid[deepest])) deepest = j
                    j++
                }
                val width = (j - i) * dt
                if (j - i <= half) {
                    drops += Dropout(deepest * dt, ((med[deepest] - lo) / range).coerceIn(0.0, 1.0), resid[deepest], width)
                }
                i = j
            } else {
                i++
            }
        }
        // Half sweeps: reversals of the smoothed course by more than half the range.
        var sweeps = 0
        var dir = 0
        var lowSeen = med[0]
        var highSeen = med[0]
        var ext = med[0]
        for (k in 1 until n) {
            val x = med[k]
            when (dir) {
                0 -> {
                    lowSeen = min(lowSeen, x)
                    highSeen = max(highSeen, x)
                    if (x - lowSeen > 0.5 * range) {
                        dir = 1
                        ext = x
                    } else if (highSeen - x > 0.5 * range) {
                        dir = -1
                        ext = x
                    }
                }
                1 -> if (x > ext) ext = x else if (ext - x > 0.5 * range) {
                    sweeps++
                    dir = -1
                    ext = x
                }
                else -> if (x < ext) ext = x else if (x - ext > 0.5 * range) {
                    sweeps++
                    dir = 1
                    ext = x
                }
            }
        }
        if (dir != 0) sweeps++
        return Result(lo, hi, drops, sigma, sweeps)
    }

    fun check(samples: FloatArray?, dt: Double, supply: Double?): CheckResult {
        val r = analyze(samples, dt)
            ?: return CheckResult("Move the pot or the throttle slowly from one end to the other and back.", Verdict.INFO, emptyList())
        val lines = ArrayList<CheckLine>()
        fun pct(x: Double) = if (supply != null && supply > 0) " (%.0f %%)".format(x / supply * 100) else ""
        lines += CheckLine("Ends", "${Units.format(r.min, "V")}${pct(r.min)} … ${Units.format(r.max, "V")}${pct(r.max)}")
        lines += CheckLine("Sweeps", "${r.sweeps} (end to end)")
        val range = r.max - r.min
        val noisy = r.noise > 0.01 * range
        lines += CheckLine("Track noise", Units.format(r.noise, "V") + " rms (%.1f %% of the range)".format(r.noise / range * 100), if (noisy) Verdict.WARN else Verdict.GOOD)
        // The same spot on several sweeps: group dropouts within 3 % of the travel.
        val spots = ArrayList<MutableList<Dropout>>()
        for (d in r.dropouts.sortedBy { it.position }) {
            val s = spots.lastOrNull()
            if (s != null && abs(d.position - s.last().position) < 0.03) s += d else spots += mutableListOf(d)
        }
        for (s in spots.take(6)) {
            val deepest = s.maxBy { abs(it.depth) }
            lines += CheckLine(
                "Dropout at %.0f %%".format(s.map { it.position }.average() * 100),
                "${Units.format(deepest.depth, "V")} for ${Units.format(deepest.width, "s")}" + if (s.size > 1) ", ${s.size} times" else "",
                Verdict.BAD,
            )
        }
        val (verdict, summary) = when {
            spots.isNotEmpty() -> Verdict.BAD to "The wiper loses the track at " + spots.joinToString(", ") { "%.0f %%".format(it.map { d -> d.position }.average() * 100) } +
                " of the travel: a worn track. On a throttle sensor this gives hesitation or a jerk at that opening."
            noisy -> Verdict.WARN to "Scratchy track: noise of %.1f %% while moving; clean it or replace the pot.".format(r.noise / range * 100)
            r.sweeps < 2 -> Verdict.INFO to "No dropouts so far: sweep from end to end and back a few times."
            else -> Verdict.GOOD to "Smooth track from ${Units.format(r.min, "V")} to ${Units.format(r.max, "V")}, no dropouts in ${r.sweeps} sweeps."
        }
        return CheckResult(summary, verdict, lines)
    }

    /**
     * A throttle sensor on 5 V swept from 0.5 to 4.5 V and back every 4 s (DEMO:POT GOOD|WORN).
     * WORN loses the wiper for 10 ms at 63 % of the travel and is scratchy.
     */
    fun demoPot(kind: String, t: Double): Double {
        var x = (t / 4.0) % 1.0
        if (x < 0) x += 1.0
        val p = if (x < 0.5) 2 * x else 2 - 2 * x
        val v = 0.5 + 4.0 * p
        if (kind != "WORN") return v
        if (p in 0.630..0.635) return 0.25
        val h = sin(floor(t / 2e-3) * 12.9898) * 43758.5453
        return v + 0.25 * (h - floor(h) - 0.5)
    }

    private fun runningMedian(v: DoubleArray, half: Int): DoubleArray {
        val n = v.size
        val out = DoubleArray(n)
        val w = DoubleArray(2 * half + 1)
        for (i in 0 until n) {
            val a = max(0, i - half)
            val b = min(n - 1, i + half)
            val m = b - a + 1
            for (k in 0 until m) w[k] = v[a + k]
            java.util.Arrays.sort(w, 0, m)
            out[i] = w[m / 2]
        }
        return out
    }
}
