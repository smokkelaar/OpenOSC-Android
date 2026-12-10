package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Timing and jitter of a clock from one record: every rising edge is timed (interpolated at the
 * middle level), and the phone works out the period jitter, the cycle-to-cycle jitter and the
 * time-interval error (TIE: each edge against an ideal clock fitted to them all). The TIE's
 * spectrum shows what modulates the clock (a spread-spectrum sweep, a switching regulator, mains
 * hum), and the frequency over time shows its shape. The scope's own limit (noise over the edge's
 * slope, or the sample interval for edges faster than a sample) is given, so a clean clock is
 * not mistaken for a jittery one.
 */
object Timing {
    data class Component(val frequency: Double, val amplitude: Double)

    class Result(
        /** True when the edges are faster than one sample interval. */
        val unresolved: Boolean,
        /** Rising edge times (s, the record's time). */
        val edges: DoubleArray,
        val frequency: Double,
        /** Standard uncertainty of [frequency] from the scatter of the edges about the fit (Hz). */
        val frequencySigma: Double,
        val periodRms: Double,
        val periodPkPk: Double,
        val c2cRms: Double,
        val c2cMax: Double,
        val tieRms: Double,
        val tiePkPk: Double,
        /** Timing noise of one edge from the trace's noise and slope (s). */
        val floor: Double,
        /** The frequency over time, smoothed over [smoothing] periods: times (s) and deviation (ppm). */
        val trackT: DoubleArray,
        val trackPpm: DoubleArray,
        val smoothing: Int,
        /** TIE per edge (s). */
        val tie: DoubleArray,
        /** TIE spectrum: peak amplitude (s) per bin of [binHz], from bin 0. */
        val spectrum: DoubleArray,
        val binHz: Double,
        /** The strongest component of the TIE, when it stands out of the rest. */
        val main: Component?,
        /** Peak-to-peak of the smoothed frequency, in % of the mean. */
        val deviationPct: Double,
        val summary: String,
    ) {
        val period get() = 1 / frequency
    }

    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)

    /** In-place radix-2 FFT; the size must be a power of two. */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k
                    val b = a + len / 2
                    val xr = re[b] * cr - im[b] * ci
                    val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    val nr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Rising-edge times at [level] with [hysteresis], and the slope at each (V/s). */
    private fun edges(v: FloatArray, t0: Double, dt: Double, level: Double, hysteresis: Double): Pair<DoubleArray, DoubleArray> {
        val times = ArrayList<Double>()
        val slopes = ArrayList<Double>()
        var armed = v[0] < level - hysteresis
        for (i in 1 until v.size) {
            val x = v[i]
            if (!armed) {
                if (x < level - hysteresis) armed = true
                continue
            }
            val prev = v[i - 1]
            if (prev < level && x >= level) {
                val f = (level - prev) / (x - prev)
                times += t0 + (i - 1 + f) * dt
                slopes += (x - prev) / dt
                armed = false
            }
        }
        return times.toDoubleArray() to slopes.toDoubleArray()
    }

    /** Noise of the trace (V) from second differences, which a slope or a slow curve leaves out. */
    private fun noise(v: FloatArray): Double {
        val n = v.size
        val d = DoubleArray(n - 2) { abs(v[it + 2] - 2.0 * v[it + 1] + v[it]) }
        d.sort()
        return d[d.size / 2] * 1.4826 / sqrt(6.0)
    }

    private fun lsb(v: FloatArray): Double {
        val s = v.copyOf().also { it.sort() }
        var q = 0.0
        for (i in 1 until s.size) {
            val d = (s[i] - s[i - 1]).toDouble()
            if (d > 1e-7 && (q == 0.0 || d < q)) q = d
        }
        return q
    }

    /** Analyses the rising edges of [v] (samples [dt] apart, the first at [t0]); null without enough edges. */
    fun analyze(v: FloatArray?, t0: Double, dt: Double, level: Double? = null): Result? {
        if (v == null || v.size < 64 || dt <= 0) return null
        val sorted = v.copyOf().also { it.sort() }
        val lo = sorted[(sorted.size * 0.01).toInt()].toDouble()
        val hi = sorted[(sorted.size * 0.99).toInt().coerceAtMost(sorted.size - 1)].toDouble()
        val span = hi - lo
        val q = lsb(v)
        if (span <= 0 || span < 6 * q) return null
        val (t, slopes) = edges(v, t0, dt, level ?: ((lo + hi) / 2), 0.1 * span)
        val k = t.size
        if (k < 8) return null
        // An ideal clock fitted to the edges: t ≈ a + i·T.
        val meanI = (k - 1) / 2.0
        val meanT = t.average()
        var sxy = 0.0
        var sxx = 0.0
        for (i in 0 until k) {
            sxy += (i - meanI) * (t[i] - meanT)
            sxx += (i - meanI) * (i - meanI)
        }
        val period = sxy / sxx
        if (period <= 0) return null
        val f0 = 1 / period
        val tie = DoubleArray(k) { t[it] - (meanT + (it - meanI) * period) }
        val p = DoubleArray(k - 1) { t[it + 1] - t[it] }
        val pMean = p.average()
        val periodRms = sqrt(p.sumOf { (it - pMean) * (it - pMean) } / p.size)
        val c2c = DoubleArray(p.size - 1) { p[it + 1] - p[it] }
        val c2cRms = sqrt(c2c.sumOf { it * it } / c2c.size)
        val tieRms = sqrt(tie.sumOf { it * it } / k)
        val slopeSigma = sqrt(tie.sumOf { it * it } / (k - 2)) / sqrt(sxx)
        val frequencySigma = f0 * slopeSigma / period
        // The scope's limit: voltage noise over the slope, or the sample grid for an edge within one sample.
        val sigmaV = max(noise(v), q / sqrt(12.0))
        val slope = slopes.average()
        val unresolved = slope * dt > 0.7 * span
        val floorNoise = sigmaV / slope
        val floor = sqrt(floorNoise * floorNoise + if (unresolved) dt * dt / 12 else 0.0)

        // TIE spectrum, Hann window, zero-padded to a power of two; sampled once per period.
        var nfft = 1
        while (nfft < k) nfft = nfft shl 1
        val re = DoubleArray(nfft)
        val im = DoubleArray(nfft)
        var wsum = 0.0
        for (i in 0 until k) {
            val w = 0.5 - 0.5 * cos(2 * PI * i / (k - 1))
            re[i] = tie[i] * w
            wsum += w
        }
        fft(re, im)
        val bins = nfft / 2
        val spectrum = DoubleArray(bins) { 2 * sqrt(re[it] * re[it] + im[it] * im[it]) / wsum }
        val binHz = f0 / nfft
        // The strongest bin above the slow wander of the first bins, when it stands out of the rest.
        var main: Component? = null
        val first = (nfft / k * 3).coerceAtLeast(3)
        if (bins > first + 4) {
            var best = first
            for (i in first until bins) if (spectrum[i] > spectrum[best]) best = i
            val rest = spectrum.copyOfRange(first, bins).also { it.sort() }
            val median = rest[rest.size / 2]
            // Edges faster than a sample leave a beat between the clock and the sample clock in the
            // TIE (a sawtooth of about ±dt/2), so a component must stand well above that.
            val minimum = (if (unresolved) 2.0 else 0.5) * floor
            if (spectrum[best] > 8 * median && spectrum[best] > minimum && best < bins - 1) {
                // Parabolic peak on the log magnitudes for a finer frequency.
                val a = ln(spectrum[best - 1].coerceAtLeast(1e-30))
                val b = ln(spectrum[best].coerceAtLeast(1e-30))
                val c = ln(spectrum[best + 1].coerceAtLeast(1e-30))
                val den = a - 2 * b + c
                val off = if (den < 0) (0.5 * (a - c) / den).coerceIn(-0.5, 0.5) else 0.0
                // Hann's scalloping: a peak between bins reads up to 15 % low.
                val amp = spectrum[best] / (1 - 0.15 * (2 * abs(off)).coerceAtMost(1.0) * (2 * abs(off)).coerceAtMost(1.0))
                main = Component((best + off) * binHz, amp)
            }
        }

        // Frequency over time, smoothed over a sixteenth of the main component's period.
        val m = main?.let { (f0 / it.frequency / 16).roundToInt() } ?: (p.size / 200)
        val smoothing = m.coerceIn(1, (p.size / 4).coerceAtLeast(1))
        val nTrack = p.size - smoothing + 1
        val trackT = DoubleArray(nTrack)
        val trackPpm = DoubleArray(nTrack)
        var acc = 0.0
        for (i in p.indices) {
            acc += p[i]
            if (i >= smoothing) acc -= p[i - smoothing]
            if (i >= smoothing - 1) {
                val j = i - smoothing + 1
                val pm = acc / smoothing
                trackT[j] = (t[j] + t[i + 1]) / 2
                trackPpm[j] = (period / pm - 1) * 1e6
            }
        }
        val deviationPct = (trackPpm.max() - trackPpm.min()) / 1e4

        val summary = describe(f0, main, deviationPct, tieRms, periodRms, floor) +
            if (unresolved) " The edges are faster than one sample, so each is timed to about ±${fmt(dt / 2, "s")}: a faster time base resolves more." else ""
        return Result(
            unresolved = unresolved,
            edges = t, frequency = f0, frequencySigma = frequencySigma,
            periodRms = periodRms, periodPkPk = p.max() - p.min(),
            c2cRms = c2cRms, c2cMax = c2c.maxOf { abs(it) },
            tieRms = tieRms, tiePkPk = tie.max() - tie.min(),
            floor = floor,
            trackT = trackT, trackPpm = trackPpm, smoothing = smoothing,
            tie = tie, spectrum = spectrum, binHz = binHz,
            main = main, deviationPct = deviationPct, summary = summary,
        )
    }

    private fun near(f: Double, target: Double, tol: Double) = abs(f - target) <= tol

    private fun describe(f0: Double, main: Component?, deviationPct: Double, tieRms: Double, periodRms: Double, floor: Double): String {
        if (main != null) {
            val fm = main.frequency
            // Frequency deviation of a sine modulation with this TIE amplitude: Δf/f = 2π·fm·A.
            val devPct = 2 * PI * fm * main.amplitude * 100
            return when {
                // Spread-spectrum clocks (PCIe, SATA, USB 3, DDR, display links) sweep at 30–33 kHz.
                fm in 25e3..40e3 && deviationPct in 0.1..3.0 ->
                    "Spread-spectrum clock: the frequency sweeps ${"%.2f".format(deviationPct)} % peak to peak at ${fmt(fm, "Hz")}. " +
                        "Normal for PC, display and memory clocks (it spreads the emission); not a fault."
                listOf(50.0, 60.0, 100.0, 120.0).any { near(fm, it, max(1.0, fm * 0.02)) } ->
                    "Periodic jitter at ${fmt(fm, "Hz")} (mains or twice mains): hum on the oscillator's supply or ground; " +
                        "TIE ±${fmt(main.amplitude, "s")}."
                else ->
                    "Periodic jitter at ${fmt(fm, "Hz")}, TIE ±${fmt(main.amplitude, "s")} (±${"%.3g".format(devPct / 2)} % in frequency): " +
                        "something at that frequency modulates the clock, such as a switching regulator on its supply, a PLL's loop or a nearby PWM."
            }
        }
        return if (tieRms < 2 * floor) {
            "Clean clock: the jitter (TIE ${fmt(tieRms, "s")} rms) is at the limit of this capture (${fmt(floor, "s")} per edge). " +
                "A faster time base or a steeper edge resolves more."
        } else {
            "Random jitter: TIE ${fmt(tieRms, "s")} rms and period jitter ${fmt(periodRms, "s")} rms, with no periodic component; " +
                "the scope's limit is ${fmt(floor, "s")} per edge."
        }
    }

    /**
     * A demo clock (V at time [t], s): a 3.3 V square of 1 MHz with 20 ns edges.
     * SSC: a 0.5 % triangle down-spread at 31.5 kHz. PJ: periodic jitter of ±5 ns at 200 kHz. CLEAN: neither.
     */
    fun demoClock(kind: String, t: Double): Double {
        val f0 = 1e6
        val cycles = when (kind) {
            "SSC" -> {
                val fm = 31.5e3
                val delta = 0.005
                // The integral of a 0..1 triangle of period 1.
                val x = t * fm
                val k = floor(x)
                val u = x - k
                val g = if (u < 0.5) u * u else -u * u + 2 * u - 0.5
                f0 * (t - delta * (k * 0.5 + g) / fm)
            }
            "PJ" -> f0 * t + 0.005 * sin(2 * PI * 200e3 * t)
            else -> f0 * t
        }
        val x = cycles - floor(cycles)
        val e = 0.02
        val level = when {
            x < e -> x / e
            x < 0.5 -> 1.0
            x < 0.5 + e -> 1 - (x - 0.5) / e
            else -> 0.0
        }
        return 3.3 * level
    }
}
