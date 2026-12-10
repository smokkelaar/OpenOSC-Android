package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Switch-mode converters seen on their switch node: the point where the switch, the diode (or a
 * second switch) and the inductor meet. The square wave there tells how the converter works:
 * - the switching frequency and the duty, and with the input and output voltage entered, how far
 *   the duty is above the lossless value (the converter makes up for its losses with duty);
 * - continuous or discontinuous inductor current: in DCM the current runs dry before the next
 *   pulse and the node rings around the output (buck) or the input (boost);
 * - pulses the controller skips at light load, and long pauses (burst mode, or hiccup from an
 *   overload or a short);
 * - a duty that swings slowly from pulse to pulse: an unstable control loop, the classic sign of
 *   an output capacitor that has dried out;
 * - spikes on the edges (layout, snubber, the switch's voltage rating).
 */
object SwitchNode {
    data class Result(
        val frequency: Double,
        /** Median on-time over the period, 0–1. */
        val duty: Double,
        /** Rms variation of the duty from pulse to pulse (as a fraction, not relative). */
        val dutySpread: Double,
        val high: Double,
        val low: Double,
        val cycles: Int,
        val skipped: Int,
        val longestGap: Double,
        val dcm: Boolean,
        /** Median part of the period the node rings (DCM), 0–1. */
        val dcmFraction: Double,
        val ringLevel: Double?,
        val ringFrequency: Double?,
        /** The duty's strongest slow swing: its frequency (null when none stands out) and amplitude. */
        val loopFrequency: Double?,
        val loopSwing: Double,
        /** The smallest swing this capture can tell from the sampling's own steps. */
        val loopFloor: Double,
        /** Rms variation of the period, relative. */
        val frequencySpread: Double,
        /** Rms of the duty's and the period's variation that the sampling steps alone give. */
        val stepFloor: Double,
        /** Typical peak above the high level just after a rising edge, and below the low level after a falling one. */
        val overshoot: Double,
        val undershoot: Double,
        /** The edges fall between two samples: timing per edge only to ±dt/2. */
        val unresolved: Boolean,
    )

    /** "12/5": the input and the output voltage (either may be left out). */
    fun parse(text: String): Pair<Double?, Double?> {
        val parts = text.split('/', ',', ';', ' ').filter { it.isNotBlank() }
        return parts.getOrNull(0)?.let { Units.parse(it) }?.takeIf { it > 0 } to
            parts.getOrNull(1)?.let { Units.parse(it) }?.takeIf { it > 0 }
    }

    fun analyze(samples: FloatArray?, dt: Double): Result? {
        if (samples == null || samples.size < 64 || dt <= 0) return null
        val v = DoubleArray(samples.size) { samples[it].toDouble() }
        val n = v.size
        val sorted = v.sortedArray()
        val p2 = sorted[(n * 0.02).toInt()]
        val p98 = sorted[(n * 0.98).toInt().coerceAtMost(n - 1)]
        val span0 = p98 - p2
        if (span0 <= 0.05) return null
        // The plateaus: medians of the bottom and top fifth of the range, so a ring between them
        // (DCM) does not pull the levels.
        val loEnd = upperBound(sorted, p2 + 0.2 * span0)
        val hiStart = upperBound(sorted, p98 - 0.2 * span0)
        if (loEnd < n * 0.03 || n - hiStart < n * 0.03) return null
        val low = sorted[loEnd / 2]
        val high = sorted[(hiStart + n) / 2]
        val span = high - low
        // Above the noise and the ADC's steps: the median step from sample to sample is the
        // plateaus' noise (edges are rare), the smallest gap between levels the ADC's step.
        val steps = DoubleArray(n - 1) { abs(v[it + 1] - v[it]) }.sortedArray()
        var lsb = Double.MAX_VALUE
        for (i in 1 until n) {
            val g = sorted[i] - sorted[i - 1]
            if (g > 1e-9 && g < lsb) lsb = g
        }
        if (lsb == Double.MAX_VALUE) lsb = 0.0
        if (span <= max(0.05, max(8 * 1.05 * steps[steps.size / 2], 6 * lsb))) return null
        val mid = (low + high) / 2
        val up = low + 0.6 * span
        val down = low + 0.4 * span

        // Every crossing with hysteresis, timed at the mid level; then high intervals.
        val starts = ArrayList<Double>()
        val ends = ArrayList<Double>()
        // Whether an edge jumps most of the way in one sample, so its time is only known to a step.
        val startSharp = ArrayList<Boolean>()
        val endSharp = ArrayList<Boolean>()
        var state = v[0] > mid
        for (i in 1 until n) {
            if (!state && v[i] >= up) {
                state = true
                var j = i
                while (j > 1 && v[j - 1] >= mid) j--
                if (v[j - 1] < mid && v[j] >= mid) {
                    starts += (j - 1 + (mid - v[j - 1]) / (v[j] - v[j - 1])) * dt
                    startSharp += abs(v[j] - v[j - 1]) > 0.45 * span
                }
            } else if (state && v[i] <= down) {
                state = false
                var j = i
                while (j > 1 && v[j - 1] <= mid) j--
                if (v[j - 1] > mid && v[j] <= mid) {
                    if (starts.size > ends.size) {
                        ends += (j - 1 + (v[j - 1] - mid) / (v[j - 1] - v[j])) * dt
                        endSharp += abs(v[j] - v[j - 1]) > 0.45 * span
                    }
                }
            }
        }
        // Pair every rise with its fall. A pulse sits on the high plateau; a lobe of ringing (DCM)
        // only peaks, and is shorter.
        val band = 0.15 * span
        val pulseIdx = starts.indices.filter { it < ends.size }.filter { k ->
            val a = starts[k]
            val b = ends[k]
            val i0 = ceil(a / dt).toInt()
            val i1 = floor(b / dt).toInt().coerceAtMost(n - 1)
            var inBand = 0
            for (i in i0..i1) if (abs(v[i] - high) <= band) inBand++
            i1 >= i0 && inBand >= 0.3 * (i1 - i0 + 1)
        }
        if (pulseIdx.size < 3) return null
        val widths = pulseIdx.map { ends[it] - starts[it] }.sorted()
        val wRef = widths[((widths.size - 1) * 0.9).toInt()]
        val keptIdx = pulseIdx.filter { ends[it] - starts[it] >= 0.4 * wRef }
        if (keptIdx.size < 3) return null
        val kept = keptIdx.map { starts[it] to ends[it] }
        val sharp = keptIdx.count { startSharp[it] } + keptIdx.count { endSharp[it] }

        val periods = (0 until kept.size - 1).map { kept[it + 1].first - kept[it].first }
        val typical = median(periods)
        if (typical <= 0) return null
        val normal = periods.indices.filter { periods[it] < 1.6 * typical }
        if (normal.size < 2) return null
        // Means, not medians: an edge between two samples is timed to a step, and a median of
        // steps is a step off.
        val period = normal.sumOf { periods[it] } / normal.size
        var skipped = 0
        for (p in periods) if (p >= 1.6 * period) skipped += (p / period).roundToInt() - 1
        val longestGap = periods.max()
        val duties = normal.map { (kept[it].second - kept[it].first) / periods[it] }
        val dutyMean = duties.average()
        val duty = dutyMean
        val dutySpread = sqrt(duties.sumOf { (it - dutyMean) * (it - dutyMean) } / duties.size)
        val frequencySpread = sqrt(normal.sumOf { val r = periods[it] / period - 1; r * r } / normal.size)
        val unresolved = sharp > keptIdx.size
        // What the sampling alone gives: each edge timed to ±dt/2 when it falls between samples.
        val stepFloor = (if (unresolved) 0.41 else 0.1) * dt / period

        // The slow swing of the duty: a spectrum of the duty sequence at the pulses' own times.
        // Control loops cross over well below the switching frequency, so look up to fsw/8.
        val loopFloor = max(0.01, 3.6 * stepFloor)
        var loopFrequency: Double? = null
        var loopSwing = 0.0
        if (normal.size >= 24) {
            val tk = normal.map { kept[it].first }
            val xk = duties.map { it - dutyMean }
            val tSpan = tk.last() - tk.first()
            val fMin = 2.0 / tSpan
            val fMax = 1.0 / period / 8
            val df = 1.0 / (3 * tSpan)
            if (fMax > fMin + 8 * df) {
                val amps = ArrayList<Double>()
                var best = 0.0
                var bestF = 0.0
                var f = fMin
                while (f <= fMax) {
                    var re = 0.0
                    var im = 0.0
                    for (k in tk.indices) {
                        val ph = 2 * PI * f * (tk[k] - tk[0])
                        re += xk[k] * cos(ph)
                        im -= xk[k] * sin(ph)
                    }
                    val a = 2 * hypot(re, im) / tk.size
                    amps += a
                    if (a > best) {
                        best = a
                        bestF = f
                    }
                    f += df
                }
                loopSwing = best
                if (best > 4 * median(amps) && best > loopFloor) loopFrequency = bestF
            }
        }

        // The DCM ring: samples in a period that sit on neither plateau, away from the edges.
        val guard = max(2, ceil(0.03 * period / dt).toInt())
        val w = if (period / dt < 40) 1 else 2
        fun settled(i: Int): Boolean {
            val a = max(0, i - w)
            val b = min(n - 1, i + w)
            var allLow = true
            var allHigh = true
            for (j in a..b) {
                if (abs(v[j] - low) > band) allLow = false
                if (abs(v[j] - high) > band) allHigh = false
            }
            return allLow || allHigh
        }
        val fractions = ArrayList<Double>()
        val ringLevels = ArrayList<Double>()
        val ringFreqs = ArrayList<Double>()
        val overs = ArrayList<Double>()
        val unders = ArrayList<Double>()
        for (idx in normal) {
            val r0 = kept[idx].first / dt
            val f0 = kept[idx].second / dt
            val r1 = kept[idx + 1].first / dt
            val i0 = ceil(r0).toInt()
            val i1 = min(n - 1, floor(r1).toInt())
            if (i1 - i0 < 6) continue
            var ring = 0
            var runStart = -1
            var bestStart = -1
            var bestLen = 0
            for (i in i0..i1) {
                val nearEdge = i - r0 < guard || abs(i - f0) < guard || r1 - i < guard
                val ringing = !nearEdge && !settled(i)
                if (ringing) {
                    ring++
                    if (runStart < 0) runStart = i
                    if (i - runStart + 1 > bestLen) {
                        bestLen = i - runStart + 1
                        bestStart = runStart
                    }
                } else {
                    runStart = -1
                }
            }
            val frac = ring.toDouble() / (i1 - i0 + 1)
            fractions += frac
            if (bestLen >= 6) {
                var s = 0.0
                for (i in bestStart until bestStart + bestLen) s += v[i]
                val level = s / bestLen
                ringLevels += level
                // Crossings of its own mean, with a little hysteresis.
                val hy = 0.03 * span
                var above = v[bestStart] > level
                var crossings = 0
                var first = -1
                var last = -1
                for (i in bestStart + 1 until bestStart + bestLen) {
                    if (!above && v[i] > level + hy) {
                        above = true
                        crossings++
                        if (first < 0) first = i
                        last = i
                    } else if (above && v[i] < level - hy) {
                        above = false
                        crossings++
                        if (first < 0) first = i
                        last = i
                    }
                }
                if (crossings >= 3 && last > first) ringFreqs += (crossings - 1) / 2.0 / ((last - first) * dt)
            }
            // Spikes just after the edges.
            var mx = Double.NEGATIVE_INFINITY
            for (i in i0..min(i1, i0 + guard)) mx = max(mx, v[i])
            overs += mx - high
            val fi = ceil(f0).toInt()
            var mn = Double.POSITIVE_INFINITY
            for (i in fi..min(i1, fi + guard)) mn = min(mn, v[i])
            if (mn.isFinite()) unders += low - mn
        }
        val ringCycles = fractions.count { it >= 0.05 }
        val dcm = fractions.isNotEmpty() && ringCycles >= fractions.size / 2.0
        val dcmFraction = if (dcm) median(fractions.filter { it >= 0.05 }) else 0.0
        return Result(
            frequency = 1.0 / period,
            duty = duty,
            dutySpread = dutySpread,
            high = high,
            low = low,
            cycles = kept.size,
            skipped = skipped,
            longestGap = longestGap,
            dcm = dcm,
            dcmFraction = dcmFraction,
            ringLevel = if (dcm && ringLevels.isNotEmpty()) median(ringLevels) else null,
            ringFrequency = if (dcm && ringFreqs.isNotEmpty()) median(ringFreqs) else null,
            loopFrequency = loopFrequency,
            loopSwing = loopSwing,
            loopFloor = loopFloor,
            frequencySpread = frequencySpread,
            stepFloor = stepFloor,
            overshoot = if (overs.isEmpty()) 0.0 else max(0.0, median(overs)),
            undershoot = if (unders.isEmpty()) 0.0 else max(0.0, median(unders)),
            unresolved = unresolved,
        )
    }

    fun check(samples: FloatArray?, dt: Double, vin: Double?, vout: Double?): CheckResult {
        if (samples == null || dt <= 0) return CheckResult("Waiting for a frame…", Verdict.INFO, emptyList())
        val r = analyze(samples, dt)
            ?: return CheckResult(
                "No switching on CH1: probe the switch node (the inductor's end that jumps between ground and the input).",
                Verdict.INFO, emptyList(),
            )
        val lines = mutableListOf<CheckLine>()
        val issues = mutableListOf<Pair<Verdict, String>>()
        lines += CheckLine("Switching", Units.format(r.frequency, "Hz", 4))
        val dutyVaries = r.dutySpread >= max(0.002, 1.5 * r.stepFloor)
        lines += CheckLine("Duty", "%.1f %%".format(r.duty * 100) + if (dutyVaries) " (±%.1f %%)".format(r.dutySpread * 100) else "")
        lines += CheckLine("Levels", "${Units.format(r.low, "V")} … ${Units.format(r.high, "V")}")
        if (r.dcm) {
            val ring = buildString {
                append("DCM, rings")
                r.ringFrequency?.let { append(" at ${Units.format(it, "Hz", 3)}") }
                r.ringLevel?.let { append(" around ${Units.format(it, "V")}") }
                append(", %.0f %% of the period".format(r.dcmFraction * 100))
            }
            lines += CheckLine("Inductor current", ring)
        } else {
            lines += CheckLine("Inductor current", "Continuous (CCM)")
        }
        val gapText = Units.format(r.longestGap, "s")
        if (r.skipped > 0) {
            val long = r.longestGap > 50 / r.frequency
            val v = if (long) Verdict.WARN else Verdict.INFO
            lines += CheckLine("Pulses", "${r.cycles}, ${r.skipped} skipped (longest gap $gapText)", v)
            if (long) issues += Verdict.WARN to "bursts with long pauses: burst mode at light load, or hiccup from an overload or a short on the output"
        } else {
            lines += CheckLine("Pulses", "${r.cycles}, none skipped")
        }
        if (r.frequencySpread > max(0.01, 1.5 * r.stepFloor)) {
            lines += CheckLine("Frequency varies", "±%.1f %% (spread spectrum, or constant on-time control)".format(r.frequencySpread * 100))
        }
        val loop = r.loopFrequency
        if (loop != null) {
            val v = if (r.loopSwing > 0.06) Verdict.BAD else Verdict.WARN
            lines += CheckLine("Control loop", "duty swings ±%.1f %% at %s".format(r.loopSwing * 100, Units.format(loop, "Hz", 3)), v)
            issues += v to "the control loop oscillates (duty swings ±%.1f %% at %s): a dried-out or wrong output capacitor (ESR), or the compensation".format(
                r.loopSwing * 100, Units.format(loop, "Hz", 3),
            )
        } else {
            lines += CheckLine("Control loop", "steady (any swing below ±%.1f %%)".format(max(r.loopSwing, r.loopFloor) * 100), Verdict.GOOD)
        }
        fun spike(x: Double, sign: String) = if (x < 1e-3) "0 V" else sign + Units.format(x, "V")
        val spikes = "${spike(r.overshoot, "+")} / ${spike(r.undershoot, "−")}"
        if (r.overshoot > 0.3 * (r.high - r.low)) {
            lines += CheckLine("Edge spikes", spikes, Verdict.WARN)
            issues += Verdict.WARN to "large spikes on the rising edge: check the switch's voltage rating and the snubber (and use the probe's ground spring, a long ground lead rings too)"
        } else {
            lines += CheckLine("Edge spikes", spikes)
        }
        // The topology from the levels: a buck's node swings to its input, a boost's to its output.
        val buck = vout != null && vout < 0.9 * r.high
        val boost = vout != null && abs(vout - r.high) <= 0.15 * r.high
        if (vin != null && (vout == null || buck) && r.high < 0.85 * vin) {
            lines += CheckLine("High level", "${Units.format(r.high, "V")}, input ${Units.format(vin, "V")}", Verdict.WARN)
            issues += Verdict.WARN to "the node does not reach the input: a weak high-side switch, or the input sags under load"
        }
        if (buck && vout != null) {
            val ideal = vout / r.high
            if (r.dcm) {
                lines += CheckLine("Duty against Vout/Vin", "%.1f %% vs %.1f %% (below it in DCM, as expected)".format(r.duty * 100, ideal * 100))
            } else {
                val excess = r.duty / ideal - 1
                val v = if (excess > 0.25) Verdict.WARN else Verdict.GOOD
                lines += CheckLine("Duty against Vout/Vin", "%.1f %% vs %.1f %% (%+.0f %%)".format(r.duty * 100, ideal * 100, excess * 100), v)
                if (excess > 0.25) issues += Verdict.WARN to "the duty is far above the lossless value: large losses (a hot switch, diode or inductor) or a load beyond the converter"
            }
            r.ringLevel?.let { lv ->
                if (abs(lv - vout) > 0.25 * vout) lines += CheckLine("Ring level", "${Units.format(lv, "V")}, not near the output: another topology?")
            }
        } else if (boost && !r.dcm) {
            lines += CheckLine("Input (from the duty)", Units.format((1 - r.duty) * r.high, "V"))
        }
        if (r.unresolved) lines += CheckLine("Resolution", "edges fall between samples: stop for the full record, or a faster time base, for finer timing")
        val worst = issues.maxByOrNull { it.first.ordinal }
        val summary = when {
            worst != null -> worst.second.replaceFirstChar { it.uppercase() } + "."
            r.dcm && r.skipped > 0 -> "Light load: discontinuous current with skipped pulses, normal for many converters."
            r.dcm -> "Steady switching in discontinuous mode (light load)."
            else -> "Steady switching, continuous inductor current."
        }
        val verdict = worst?.first ?: Verdict.GOOD
        return CheckResult(summary, verdict, lines)
    }

    // ------------------------------------------------------------------ demo

    /**
     * A 12 → 5 V synchronous buck at 500 kHz (DEMO:SMPS): GOOD runs in CCM, DCM at light load
     * rings at 2 MHz around the output, SKIP leaves every fourth pulse out, LOOP has a control
     * loop that oscillates at 15 kHz (the duty swings ±8 %).
     */
    fun demoNode(kind: String, t: Double): Double {
        val period = 2e-6
        val vin = 12.0
        val vout = 5.0
        val rise = 15e-9
        val k = floor(t / period)
        val x = t - k * period
        val skip = kind == "SKIP" && Math.floorMod(k.toLong(), 4L) == 3L
        val dcm = kind == "DCM" || kind == "SKIP"
        val duty = when (kind) {
            "LOOP" -> 0.44 + 0.08 * sin(2 * PI * 15e3 * k * period)
            "DCM", "SKIP" -> 0.2
            else -> 0.44
        }
        val on = duty * period
        // DCM: the current runs dry after on·(Vin − Vout)/Vout of off-time, then L rings with the node's capacitance.
        val dry = on + on * (vin - vout) / vout
        fun ring(s: Double) = vout - vout * exp(-s / 600e-9) * cos(2 * PI * 2e6 * s)
        if (skip) return ring(x + period - dry)
        return when {
            x < rise -> -0.05 + (vin + 0.05) * x / rise
            x < on -> vin + 1.2 * exp(-(x - rise) / 25e-9) * cos(2 * PI * 60e6 * (x - rise))
            x < on + rise -> vin - (vin + 0.7) * (x - on) / rise
            x < on + rise + 20e-9 -> -0.7 // the body diode until the low-side switch turns on
            dcm && x >= dry -> ring(x - dry)
            else -> -0.05
        }
    }

    private fun upperBound(sorted: DoubleArray, value: Double): Int {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (sorted[m] <= value) lo = m + 1 else hi = m
        }
        return lo
    }

    private fun median(xs: List<Double>): Double {
        if (xs.isEmpty()) return 0.0
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }
}
