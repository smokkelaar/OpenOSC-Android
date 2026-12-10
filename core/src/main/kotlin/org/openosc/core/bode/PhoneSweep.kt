package org.openosc.core.bode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.openosc.core.model.Frame
import org.openosc.core.model.FrameKind
import org.openosc.core.model.Trace
import org.openosc.core.scope.Ladders
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scope.Units
import org.openosc.core.scpi.ScpiSession
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** What a phone-driven sweep measures. */
enum class SweepMode(val label: String) {
    /** Generator into the circuit and CH1, circuit output on CH2: gain and phase CH2/CH1. */
    RESPONSE("Frequency response"),

    /** Generator → sense resistor → part → COM, CH1 on the part, CH2 on the generator: |Z| and phase. */
    IMPEDANCE("Impedance"),

    /** Generator → amplifier → loudspeaker, CH1 on the drive, the phone's microphone listens: relative level. */
    ACOUSTIC("Acoustic (microphone)"),
}

/**
 * Something that hears the generator's tone, such as the phone's microphone: the amplitude of
 * [freq] over a fresh stretch of at least [minPeriods] periods, in its own units. Null when it
 * cannot listen.
 */
interface ToneMeter {
    suspend fun amplitude(freq: Double, minPeriods: Int = 20): Double?
    fun close() {}
}

data class SweepPlan(
    val startHz: Double = 20.0,
    val stopHz: Double = 20_000.0,
    val pointsPerDecade: Int = 10,
    /** Frames averaged per point (their CH2/CH1 ratios are averaged, so trigger jitter does not matter). */
    val averages: Int = 2,
    /** Wait after each frequency change before frames count, for the circuit to settle. */
    val settleMs: Long = 120,
    val mode: SweepMode = SweepMode.RESPONSE,
    val senseOhms: Double = 100.0,
    /** After the sweep, measure extra points around peaks, dips and resonances. */
    val refine: Boolean = true,
) {
    fun frequencies(): List<Double> {
        val a = min(startHz, stopHz).coerceAtLeast(PhoneSweepMath.MIN_HZ)
        val b = max(startHz, stopHz)
        val decades = log10(b / a)
        val n = max(2, (decades * pointsPerDecade).roundToInt() + 1)
        return List(n) { i -> a * 10.0.pow(decades * i / (n - 1)) }
    }
}

/**
 * One frequency of a phone sweep: the complex ratio CH2/CH1 (averaged over frames) and the
 * channel amplitudes, which say how far the numbers can be trusted.
 */
data class SweepSample(
    val freq: Double,
    val re: Double,
    val im: Double,
    val ch1Volts: Double,
    val ch2Volts: Double,
    val flags: Int,
)

/** One point of an impedance sweep. Null values are not trustworthy at that frequency. */
data class ImpedancePoint(val freq: Double, val ohms: Double?, val phaseDeg: Double?, val flags: Int) {
    val resistance: Double? get() = if (ohms != null && phaseDeg != null) ohms * cos(Math.toRadians(phaseDeg)) else null
    val reactance: Double? get() = if (ohms != null && phaseDeg != null) ohms * sin(Math.toRadians(phaseDeg)) else null
}

/** The maths of the phone sweep, free of any instrument so it can be tested on its own. */
object PhoneSweepMath {
    const val MIN_HZ = 5.0

    /** CH1 below about a code of amplitude: gain is a guess. Same bit as the firmware's flags. */
    const val FLAG_WEAK_CH1 = 0x01
    const val FLAG_CLIPPED = 0x02
    const val FLAG_NO_FRAME = 0x04

    /** CH2 below about a code: the gain floor is still useful, the phase is not. */
    const val FLAG_WEAK_CH2 = BodeParser.WEAK_CH2

    /** Impedance far above or below the sense resistor: the value is rough. */
    const val FLAG_OUT_OF_RANGE = 0x10

    /** A level without a usable phase (the microphone path has an unknown delay). */
    const val FLAG_NO_PHASE = 0x400

    /** Smallest 1-2-5 time base that shows at least [periods] periods on the 10-division screen. */
    fun timeScaleFor(f: Double, periods: Double = 4.0): Double {
        val target = periods / (f * 10)
        var s = 1e-8
        while (s < target * 0.999) s = Units.step125(s, +1)
        return s
    }

    /**
     * Complex amplitude of [freq] in [x] (Hann window, mean removed): re, im and amplitude in
     * volts. The phase is relative to the start of the trace, the same for both channels of a frame.
     */
    fun phasor(x: FloatArray, dt: Double, freq: Double): DoubleArray {
        val n = x.size
        if (n < 8) return doubleArrayOf(0.0, 0.0, 0.0)
        var mean = 0.0
        for (v in x) mean += v
        mean /= n
        val w = 2 * PI * freq * dt
        var re = 0.0
        var im = 0.0
        var wsum = 0.0
        // Rotating phasor instead of a cos/sin per sample.
        val cd = cos(w)
        val sd = sin(w)
        var c = 1.0
        var s = 0.0
        for (i in 0 until n) {
            val win = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
            val v = (x[i] - mean) * win
            re += v * c
            im -= v * s
            wsum += win
            val nc = c * cd - s * sd
            s = s * cd + c * sd
            c = nc
        }
        re = 2 * re / wsum
        im = 2 * im / wsum
        return doubleArrayOf(re, im, hypot(re, im))
    }

    /** The volts of a trace; for peak data the middle of each min/max pair. */
    fun samples(t: Trace): FloatArray {
        val mx = t.max ?: return t.min
        return FloatArray(t.count) { (t.min[it] + mx[it]) / 2 }
    }

    /** True when any sample sits on the ends of the 8-bit range. */
    fun clipped(t: Trace): Boolean {
        val lo = t.pre.volts(1)
        val hi = t.pre.volts(254)
        val mx = t.max ?: t.min
        for (i in 0 until t.count) if (t.min[i] <= lo || mx[i] >= hi) return true
        return false
    }

    /**
     * A better V/div for a trace, or null when it is fine: clipped or above 8.6 divisions
     * peak-to-peak goes up, below 3 divisions goes down, aiming at about 7 divisions.
     */
    fun rangeFor(t: Trace): Double? {
        val vdiv = t.pre.voltsPerDiv
        if (clipped(t)) return Ladders.step(vdiv, +2, Ladders.VOLT_MIN, Ladders.VOLT_MAX).takeIf { it > vdiv * 1.01 }
        val x = samples(t)
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (v in x) {
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        val pp = (hi - lo) / vdiv
        if (pp in 3.0..8.6) return null
        val want = (hi - lo) / 7.0
        var s = Ladders.VOLT_MIN
        while (s < want && s < Ladders.VOLT_MAX) s = Ladders.step(s, +1, Ladders.VOLT_MIN, Ladders.VOLT_MAX)
        return s.takeIf { abs(it / vdiv - 1) > 0.01 }
    }

    /** One frame's contribution: CH2/CH1 and both amplitudes, or null when a channel is missing. */
    fun frameRatio(f: Frame, freq: Double): DoubleArray? {
        val a = f.trace(1) ?: return null
        val b = f.trace(2) ?: return null
        if (a.count < 32 || b.count < 32) return null
        val pa = phasor(samples(a), a.dt, freq)
        val pb = phasor(samples(b), b.dt, freq)
        // Both channels of a frame share the clock; a different start shifts the phase.
        val shift = 2 * PI * freq * (b.t0 - a.t0)
        val br = pb[0] * cos(shift) - pb[1] * sin(shift)
        val bi = pb[0] * sin(shift) + pb[1] * cos(shift)
        val den = pa[0] * pa[0] + pa[1] * pa[1]
        if (den <= 0) return doubleArrayOf(0.0, 0.0, pa[2], pb[2])
        return doubleArrayOf((br * pa[0] + bi * pa[1]) / den, (bi * pa[0] - br * pa[1]) / den, pa[2], pb[2])
    }

    /** Averages frame ratios into a sample and flags weak or clipped channels. */
    fun combine(freq: Double, frames: List<Frame>): SweepSample {
        var re = 0.0
        var im = 0.0
        var a = 0.0
        var b = 0.0
        var n = 0
        var flags = 0
        var yinc1 = 0.0
        var yinc2 = 0.0
        for (f in frames) {
            val r = frameRatio(f, freq) ?: continue
            re += r[0]
            im += r[1]
            a += r[2]
            b += r[3]
            n++
            val t1 = f.trace(1)!!
            val t2 = f.trace(2)!!
            if (clipped(t1) || clipped(t2)) flags = flags or FLAG_CLIPPED
            yinc1 = t1.pre.yinc
            yinc2 = t2.pre.yinc
        }
        if (n == 0) return SweepSample(freq, 0.0, 0.0, 0.0, 0.0, FLAG_NO_FRAME)
        a /= n
        b /= n
        if (a < yinc1) flags = flags or FLAG_WEAK_CH1
        if (b < yinc2) flags = flags or FLAG_WEAK_CH2
        return SweepSample(freq, re / n, im / n, a, b, flags)
    }

    /**
     * The thru-calibration ratio at [freq]: CH2/CH1 measured with both probes on the same
     * signal, interpolated in dB and degrees on a log-frequency axis. Null without a calibration.
     */
    fun calAt(cal: List<SweepSample>?, freq: Double): DoubleArray? {
        val c = cal?.filter { it.flags and (FLAG_NO_FRAME or FLAG_CLIPPED or FLAG_WEAK_CH1 or FLAG_WEAK_CH2) == 0 }?.sortedBy { it.freq }
        if (c.isNullOrEmpty()) return null
        fun polar(s: SweepSample) = doubleArrayOf(20 * log10(hypot(s.re, s.im).coerceAtLeast(1e-12)), atan2(s.im, s.re))
        val (db, ph) = when {
            freq <= c.first().freq -> polar(c.first()).let { it[0] to it[1] }
            freq >= c.last().freq -> polar(c.last()).let { it[0] to it[1] }
            else -> {
                val j = c.indexOfFirst { it.freq >= freq }
                val p0 = polar(c[j - 1])
                val p1 = polar(c[j])
                val t = (log10(freq) - log10(c[j - 1].freq)) / (log10(c[j].freq) - log10(c[j - 1].freq))
                var dph = p1[1] - p0[1]
                if (dph > PI) dph -= 2 * PI
                if (dph < -PI) dph += 2 * PI
                (p0[0] + (p1[0] - p0[0]) * t) to (p0[1] + dph * t)
            }
        }
        val m = 10.0.pow(db / 20)
        return doubleArrayOf(m * cos(ph), m * sin(ph))
    }

    private fun div(ar: Double, ai: Double, br: Double, bi: Double): DoubleArray {
        val d = br * br + bi * bi
        return doubleArrayOf((ar * br + ai * bi) / d, (ai * br - ar * bi) / d)
    }

    private fun wrap(deg: Double): Double {
        var d = deg % 360.0
        if (d > 180) d -= 360
        if (d <= -180) d += 360
        return d
    }

    /** Gain and phase of CH2 against CH1, corrected by the thru calibration when there is one. */
    fun response(s: SweepSample, cal: List<SweepSample>? = null): BodePoint {
        if (s.flags and FLAG_NO_FRAME != 0) return BodePoint(s.freq, null, null, s.flags)
        var h = doubleArrayOf(s.re, s.im)
        calAt(cal, s.freq)?.let { c -> h = div(h[0], h[1], c[0], c[1]) }
        val mag = hypot(h[0], h[1])
        val gainOk = s.flags and BodeParser.INVALID_GAIN == 0 && mag > 0
        val phaseOk = gainOk && s.flags and (FLAG_WEAK_CH2 or FLAG_NO_PHASE) == 0
        return BodePoint(
            s.freq,
            if (gainOk) 20 * log10(mag) else null,
            if (phaseOk) wrap(Math.toDegrees(atan2(h[1], h[0]))) else null,
            s.flags,
        )
    }

    /**
     * The part's impedance from the divider it forms with the sense resistor: with r = CH1/CH2
     * (part over drive), Z = R·r/(1 − r).
     */
    fun impedance(s: SweepSample, senseOhms: Double, cal: List<SweepSample>? = null): ImpedancePoint {
        if (s.flags and (FLAG_NO_FRAME or FLAG_CLIPPED) != 0 || hypot(s.re, s.im) == 0.0) return ImpedancePoint(s.freq, null, null, s.flags)
        // r = CH1/CH2 = 1 / (CH2/CH1), then undo the channel mismatch: true CH2/CH1 = measured / cal.
        var q = doubleArrayOf(s.re, s.im)
        calAt(cal, s.freq)?.let { c -> q = div(q[0], q[1], c[0], c[1]) }
        val r = div(1.0, 0.0, q[0], q[1])
        val oneMinus = doubleArrayOf(1 - r[0], -r[1])
        var flags = s.flags
        if (hypot(oneMinus[0], oneMinus[1]) < 0.02) flags = flags or FLAG_OUT_OF_RANGE
        if (hypot(r[0], r[1]) < 0.02) flags = flags or FLAG_OUT_OF_RANGE
        if (hypot(oneMinus[0], oneMinus[1]) < 1e-9) return ImpedancePoint(s.freq, null, null, flags or FLAG_OUT_OF_RANGE)
        val z = div(r[0] * senseOhms, r[1] * senseOhms, oneMinus[0], oneMinus[1])
        val phaseOk = flags and (FLAG_WEAK_CH1 or FLAG_WEAK_CH2) == 0
        return ImpedancePoint(s.freq, hypot(z[0], z[1]), if (phaseOk) Math.toDegrees(atan2(z[1], z[0])) else null, flags)
    }

    /**
     * Extra frequencies worth measuring after a sweep: a few points across each resonance
     * (phase through zero with |Z| peaking or dipping) or around the response's peak and its
     * −3 dB corner, where the coarse grid would blur the numbers.
     */
    fun refinement(mode: SweepMode, samples: List<SweepSample>, senseOhms: Double, cal: List<SweepSample>?, perGap: Int = 6): List<Double> {
        val s = samples.sortedBy { it.freq }
        if (s.size < 4) return emptyList()
        val gaps = LinkedHashSet<Int>() // index i: refine between s[i] and s[i+1]
        when (mode) {
            SweepMode.IMPEDANCE -> {
                val z = s.map { impedance(it, senseOhms, cal) }
                for (i in 0 until z.size - 1) {
                    val p0 = z[i].phaseDeg ?: continue
                    val p1 = z[i + 1].phaseDeg ?: continue
                    if ((p0 > 0) != (p1 > 0) && abs(p0 - p1) < 150) gaps += i
                }
                // The |Z| extreme next to each crossing as well.
                for (i in gaps.toList()) {
                    if (i > 0) gaps += i - 1
                    if (i + 1 < z.size - 1) gaps += i + 1
                }
            }
            SweepMode.RESPONSE, SweepMode.ACOUSTIC -> {
                val g = s.map { response(it, cal).gainDb }
                val valid = g.withIndex().filter { it.value != null }
                if (valid.size < 4) return emptyList()
                val peak = valid.maxBy { it.value!! }
                if (peak.index in 1 until s.size - 1 && peak.value!! > maxOf(g.first() ?: -999.0, g.last() ?: -999.0) + 1.0) {
                    gaps += peak.index - 1
                    gaps += peak.index
                }
                val ref = peak.value!! - 3
                for (i in 0 until g.size - 1) {
                    val a = g[i] ?: continue
                    val b = g[i + 1] ?: continue
                    if ((a >= ref) != (b >= ref)) gaps += i
                }
            }
        }
        val out = ArrayList<Double>()
        for (i in gaps.sorted().take(6)) {
            val la = log10(s[i].freq)
            val lb = log10(s[i + 1].freq)
            for (k in 1..perGap) out += 10.0.pow(la + (lb - la) * k / (perGap + 1))
        }
        return out
    }

    fun toCsv(samples: List<SweepSample>, mode: SweepMode, senseOhms: Double, cal: List<SweepSample>?): String = buildString {
        val sorted = samples.sortedBy { it.freq }
        when (mode) {
            SweepMode.RESPONSE, SweepMode.ACOUSTIC -> {
                append(if (mode == SweepMode.ACOUSTIC) "frequency_Hz,level_dB,phase_deg,ch1_V,microphone,flags\n" else "frequency_Hz,gain_dB,phase_deg,ch1_V,ch2_V,flags\n")
                for (s in sorted) {
                    val p = response(s, cal)
                    append(s.freq).append(',').append(p.gainDb ?: "").append(',').append(p.phaseDeg ?: "").append(',')
                        .append(s.ch1Volts).append(',').append(s.ch2Volts).append(',').append(s.flags).append('\n')
                }
            }
            SweepMode.IMPEDANCE -> {
                append("frequency_Hz,impedance_ohm,phase_deg,resistance_ohm,reactance_ohm,flags\n")
                for (s in sorted) {
                    val z = impedance(s, senseOhms, cal)
                    append(s.freq).append(',').append(z.ohms ?: "").append(',').append(z.phaseDeg ?: "").append(',')
                        .append(z.resistance ?: "").append(',').append(z.reactance ?: "").append(',').append(z.flags).append('\n')
                }
            }
        }
    }
}

enum class ImpedanceKind(val label: String) {
    RESISTOR("Resistor"),
    CAPACITOR("Capacitor"),
    INDUCTOR("Inductor"),
    SERIES_RESONANCE("Series resonance (dip)"),
    PARALLEL_RESONANCE("Parallel resonance (peak)"),
    SPEAKER("Loudspeaker"),
    UNKNOWN("Mixed"),
}

/** Thiele–Small small-signal parameters from the impedance peak (the classic Re·√r0 method). */
data class SpeakerParams(
    val reOhms: Double,
    val fsHz: Double,
    val zMaxOhms: Double,
    val f1Hz: Double,
    val f2Hz: Double,
    val qms: Double,
    val qes: Double,
    val qts: Double,
    /** Voice-coil inductance from the top of the sweep, when the coil looks inductive there. */
    val leHenry: Double?,
    /** True when Re came from the person (a meter reading), not from the sweep. */
    val reMeasured: Boolean,
)

data class ImpedanceSummary(
    val kind: ImpedanceKind,
    val minOhms: Double,
    val minHz: Double,
    val maxOhms: Double,
    val maxHz: Double,
    val resistance: Double?,
    val capacitance: Double?,
    val inductance: Double?,
    /** Series resistance of a capacitor or coil. */
    val esr: Double?,
    val resonanceHz: Double?,
    val q: Double?,
    val speaker: SpeakerParams?,
)

object ImpedanceAnalysis {
    /** [reOhms]: the speaker's DC resistance from the meter, if the person has it. */
    fun analyze(points: List<ImpedancePoint>, reOhms: Double? = null): ImpedanceSummary? {
        val p = points.filter { it.ohms != null && it.phaseDeg != null }.sortedBy { it.freq }
        if (p.size < 3) return null
        val zs = p.map { it.ohms!! }
        val iMin = zs.indices.minBy { zs[it] }
        val iMax = zs.indices.maxBy { zs[it] }
        fun summary(kind: ImpedanceKind, r: Double? = null, c: Double? = null, l: Double? = null, esr: Double? = null, f0: Double? = null, q: Double? = null, sp: SpeakerParams? = null) =
            ImpedanceSummary(kind, zs[iMin], p[iMin].freq, zs[iMax], p[iMax].freq, r, c, l, esr, f0, q, sp)

        // Phase zero crossings: + to − is a parallel resonance (|Z| peaks), − to + a series one.
        val parallel = ArrayList<Double>()
        val series = ArrayList<Double>()
        for (i in 0 until p.size - 1) {
            val a = p[i].phaseDeg!!
            val b = p[i + 1].phaseDeg!!
            if (abs(a - b) > 150) continue
            if (a > 0 && b <= 0) parallel += crossing(p[i], p[i + 1])
            if (a < 0 && b >= 0) series += crossing(p[i], p[i + 1])
        }

        val reactive = p.map { it.reactance!! }
        val resistive = p.map { it.resistance!! }

        // A peak well above its surroundings: a loudspeaker's motional resonance or an LC tank.
        for (fp in parallel) {
            val zPeak = zAt(p, fp)
            val below = p.filter { it.freq < fp }.minOfOrNull { it.ohms!! } ?: continue
            val above = p.filter { it.freq > fp }.minOfOrNull { it.ohms!! } ?: continue
            if (zPeak < 1.5 * max(below, above).coerceAtMost(min(below, above) * 4)) continue
            // Re: the lowest real part past the peak (the coil before its inductance takes over).
            val reSweep = p.filter { it.freq > fp }.minOf { it.resistance!!.coerceAtLeast(0.0) }.takeIf { it > 0 } ?: above
            val re = reOhms ?: reSweep
            val looksLikeSpeaker = re in 1.0..100.0 && fp in 10.0..2_000.0 && zPeak / re > 1.8
            if (looksLikeSpeaker) {
                speaker(p, fp, zPeak, re, reOhms != null)?.let { return summary(ImpedanceKind.SPEAKER, f0 = fp, q = it.qts, sp = it) }
            }
            return summary(ImpedanceKind.PARALLEL_RESONANCE, f0 = fp, q = halfPowerQ(p, fp, zPeak, peak = true))
        }

        // A dip with the phase through zero: a capacitor past its self-resonance, a series LC.
        for (fs in series) {
            val zDip = zAt(p, fs)
            val below = p.filter { it.freq < fs }
            val above = p.filter { it.freq > fs }
            if (below.isEmpty() || above.isEmpty()) continue
            val c = median(below.filter { it.reactance!! < -0.3 * it.ohms!! }.map { -1.0 / (2 * PI * it.freq * it.reactance!!) })
            val l = c?.let { 1.0 / ((2 * PI * fs).pow(2) * it) }
                ?: median(above.filter { it.reactance!! > 0.3 * it.ohms!! }.map { it.reactance!! / (2 * PI * it.freq) })
            val q = c?.let { (1.0 / (2 * PI * fs * it)) / zDip }
            return summary(ImpedanceKind.SERIES_RESONANCE, c = c, l = l, esr = zDip, f0 = fs, q = q)
        }

        val n = p.size
        val flat = p.count { abs(it.reactance!!) < 0.15 * it.ohms!! }
        if (flat >= 0.8 * n) return summary(ImpedanceKind.RESISTOR, r = median(zs))
        val capacitive = reactive.count { it < 0 }
        val inductive = reactive.count { it > 0 }
        // The resistive part is only well defined where it is a fair share of |Z|.
        fun esrOf(sel: List<Int>): Double? = median(sel.filter { abs(resistive[it]) > 0.25 * zs[it] }.map { resistive[it] })
        if (capacitive >= 0.7 * n) {
            val idx = p.indices.filter { reactive[it] < -0.3 * zs[it] }
            val c = median(idx.map { -1.0 / (2 * PI * p[it].freq * reactive[it]) })
            val esr = esrOf(p.indices.sortedBy { zs[it] }.take(3))
            return summary(ImpedanceKind.CAPACITOR, c = c, esr = esr)
        }
        if (inductive >= 0.7 * n) {
            val idx = p.indices.filter { reactive[it] > 0.3 * zs[it] }
            val l = median(idx.map { reactive[it] / (2 * PI * p[it].freq) })
            val r = esrOf(p.indices.take(3))
            return summary(ImpedanceKind.INDUCTOR, l = l, esr = r)
        }
        return summary(ImpedanceKind.UNKNOWN)
    }

    private fun speaker(p: List<ImpedancePoint>, fs: Double, zMax: Double, re: Double, measured: Boolean): SpeakerParams? {
        val r0 = zMax / re
        if (r0 <= 1.2) return null
        val z1 = re * sqrt(r0)
        val f1 = levelCrossing(p.filter { it.freq < fs }, z1, rising = true) ?: return null
        val f2 = levelCrossing(p.filter { it.freq > fs }, z1, rising = false) ?: return null
        if (f2 <= f1) return null
        val fsGeo = sqrt(f1 * f2)
        val qms = fsGeo * sqrt(r0) / (f2 - f1)
        val qes = qms / (r0 - 1)
        val qts = qms * qes / (qms + qes)
        val top = p.last()
        val le = if (top.freq > 5 * fs && top.reactance!! > 0) top.reactance!! / (2 * PI * top.freq) else null
        return SpeakerParams(re, fs, zMax, f1, f2, qms, qes, qts, le, measured)
    }

    /** Q from the −3 dB (1/√2) width around a peak or dip. */
    private fun halfPowerQ(p: List<ImpedancePoint>, f0: Double, z0: Double, peak: Boolean): Double? {
        val level = if (peak) z0 / sqrt(2.0) else z0 * sqrt(2.0)
        val lo = levelCrossing(p.filter { it.freq < f0 }, level, rising = peak) ?: return null
        val hi = levelCrossing(p.filter { it.freq > f0 }, level, rising = !peak) ?: return null
        return if (hi > lo) f0 / (hi - lo) else null
    }

    /** Frequency where |Z| passes [level] going up ([rising]) or down, interpolated on log axes. */
    private fun levelCrossing(seg: List<ImpedancePoint>, level: Double, rising: Boolean): Double? {
        val idx = if (rising) (seg.size - 2 downTo 0) else (0 until seg.size - 1)
        for (i in idx) {
            val a = seg[i].ohms!!
            val b = seg[i + 1].ohms!!
            val hit = if (rising) a < level && b >= level else a >= level && b < level
            if (!hit) continue
            val t = (log10(level) - log10(a)) / (log10(b) - log10(a))
            return 10.0.pow(log10(seg[i].freq) + (log10(seg[i + 1].freq) - log10(seg[i].freq)) * t)
        }
        return null
    }

    /** Frequency where the phase passes zero between two points (log-frequency interpolation). */
    private fun crossing(a: ImpedancePoint, b: ImpedancePoint): Double {
        val pa = a.phaseDeg!!
        val pb = b.phaseDeg!!
        if (pa == pb) return a.freq
        val t = pa / (pa - pb)
        return 10.0.pow(log10(a.freq) + (log10(b.freq) - log10(a.freq)) * t)
    }

    /** |Z| at [f], interpolated on log axes. */
    private fun zAt(p: List<ImpedancePoint>, f: Double): Double {
        val j = p.indexOfFirst { it.freq >= f }
        if (j <= 0) return p[if (j < 0) p.size - 1 else 0].ohms!!
        val a = p[j - 1]
        val b = p[j]
        val t = (log10(f) - log10(a.freq)) / (log10(b.freq) - log10(a.freq))
        return 10.0.pow(log10(a.ohms!!) + (log10(b.ohms!!) - log10(a.ohms!!)) * t)
    }

    private fun median(v: List<Double>): Double? {
        val s = v.filter { it.isFinite() }.sorted()
        if (s.isEmpty()) return null
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }
}

data class PhoneSweepState(
    val running: Boolean = false,
    val calibrating: Boolean = false,
    val plan: SweepPlan = SweepPlan(),
    val samples: List<SweepSample> = emptyList(),
    /** Thru calibration: CH2/CH1 with both probes on the same signal. */
    val calibration: List<SweepSample>? = null,
    val step: Int = 0,
    val total: Int = 0,
    val currentHz: Double? = null,
    val message: String? = null,
) {
    val progress: Float get() = if (total > 0) step.toFloat() / total else 0f
    val sorted: List<SweepSample> get() = samples.sortedBy { it.freq }
    fun response(): List<BodePoint> {
        if (plan.mode != SweepMode.ACOUSTIC) return sorted.map { PhoneSweepMath.response(it, calibration) }
        // The microphone's units are arbitrary: show the level relative to the loudest point.
        val raw = sorted.map { PhoneSweepMath.response(it) }
        val top = raw.mapNotNull { it.gainDb }.maxOrNull() ?: 0.0
        return raw.map { p -> p.copy(gainDb = p.gainDb?.let { it - top }) }
    }
    fun impedance(): List<ImpedancePoint> = sorted.map { PhoneSweepMath.impedance(it, plan.senseOhms, calibration) }
}

/**
 * A Bode or impedance sweep driven by the phone, for any firmware with a generator: for each
 * frequency it sets the generator and the time base, waits for fresh frames, ranges both
 * channels, and measures the CH2/CH1 ratio with a windowed DFT. Scope and generator settings
 * are put back afterwards.
 */
class PhoneSweep(
    private val session: ScpiSession,
    private val engine: ScopeEngine,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(PhoneSweepState())
    val state: StateFlow<PhoneSweepState> = _state
    private var job: Job? = null

    /** Called when a sweep ends, so the generator panel can re-read its state. */
    var onFinished: (() -> Unit)? = null

    val running: Boolean get() = job?.isActive == true

    fun start(plan: SweepPlan, calibrate: Boolean = false, tone: ToneMeter? = null) {
        if (running) {
            tone?.close()
            return
        }
        val freqs = plan.frequencies()
        _state.value = _state.value.copy(
            running = true,
            calibrating = calibrate,
            plan = plan,
            samples = if (calibrate) _state.value.samples else emptyList(),
            step = 0,
            total = freqs.size,
            currentHz = null,
            message = null,
        )
        job = scope.launch {
            try {
                sweep(plan, freqs, calibrate && plan.mode != SweepMode.ACOUSTIC, tone)
            } finally {
                tone?.close()
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    fun clearCalibration() {
        _state.value = _state.value.copy(calibration = null)
    }

    fun clearResults() {
        if (!running) _state.value = _state.value.copy(samples = emptyList(), step = 0, total = 0, message = null)
    }

    private class Saved(
        val timeScale: Double?,
        val scale: List<Double?>,
        val ac: List<Boolean?>,
        val offset: List<Double?>,
        val triggerSource: Int?,
        val triggerRising: Boolean?,
        val triggerLevel: Double?,
        val output: String?,
        val freq: String?,
        val func: String?,
    )

    private suspend fun sweep(plan: SweepPlan, freqs: List<Double>, calibrate: Boolean, tone: ToneMeter?) {
        val s0 = engine.settings.value
        val saved = Saved(
            s0?.timeScale,
            (1..2).map { s0?.channels?.getOrNull(it - 1)?.scale },
            (1..2).map { s0?.channels?.getOrNull(it - 1)?.acCoupled },
            (1..2).map { s0?.channels?.getOrNull(it - 1)?.offset },
            s0?.triggerSource,
            s0?.triggerRising,
            s0?.triggerLevel,
            session.query("OUTP?"),
            session.query("SOUR:FREQ?"),
            session.query("SOUR:FUNC?"),
        )
        val samples = ArrayList<SweepSample>()
        var error: String? = null
        try {
            session.command("SOUR:FUNC SIN")
            session.operation("OUTP ON")
            // AC coupling on both: the generator's 1.65 V bias drops out and the ratio is unaffected.
            for (ch in 1..2) {
                engine.setChannelEnabled(ch, true)
                engine.setCoupling(ch, true)
                engine.setChannelOffset(ch, 0.0)
                engine.setChannelScale(ch, 0.5)
            }
            engine.setTriggerMode("EDGE")
            engine.setTriggerSource(if (plan.mode == SweepMode.IMPEDANCE) 2 else 1)
            engine.setTriggerSlope(true)
            engine.setTriggerLevel(0.0)
            engine.setSweep(org.openosc.core.model.Sweep.AUTO)
            engine.run()
            var lastTs = 0.0
            suspend fun measure(f: Double): SweepSample {
                _state.value = _state.value.copy(currentHz = f)
                session.operation("SOUR:FREQ ${Units.scpi(f)}", timeoutMs = 4000)
                val ts = PhoneSweepMath.timeScaleFor(f)
                if (ts != lastTs) {
                    engine.setTimeScale(ts)
                    lastTs = ts
                }
                var tries = 0
                while (true) {
                    barrier()
                    val frames = freshFrames(plan.averages.coerceIn(1, 16), now() + plan.settleMs, ts)
                    if (frames.isEmpty()) return SweepSample(f, 0.0, 0.0, 0.0, 0.0, PhoneSweepMath.FLAG_NO_FRAME)
                    var changed = false
                    // The acoustic sweep leaves CH2 free; only CH1 (the drive) needs a range.
                    if (tries < 5) for (ch in if (plan.mode == SweepMode.ACOUSTIC) 1..1 else 1..2) {
                        val t = frames.last().trace(ch) ?: continue
                        PhoneSweepMath.rangeFor(t)?.let { v ->
                            engine.setChannelScale(ch, v)
                            changed = true
                        }
                    }
                    if (!changed) {
                        val sample = PhoneSweepMath.combine(f, frames)
                        if (plan.mode != SweepMode.ACOUSTIC) return sample
                        return acoustic(sample, tone?.amplitude(f))
                    }
                    tries++
                }
            }
            for ((i, f) in freqs.withIndex()) {
                samples += measure(f)
                publish(samples, calibrate, i + 1, freqs.size)
            }
            if (plan.refine && !calibrate) {
                val extra = PhoneSweepMath.refinement(plan.mode, samples, plan.senseOhms, _state.value.calibration)
                val total = freqs.size + extra.size
                for ((i, f) in extra.withIndex()) {
                    samples += measure(f)
                    publish(samples, calibrate, freqs.size + i + 1, total)
                }
            }
        } catch (e: CancellationException) {
            error = "Stopped"
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            withContext(NonCancellable) {
                restore(saved)
                val st = _state.value
                _state.value = st.copy(
                    running = false,
                    calibrating = false,
                    currentHz = null,
                    calibration = if (calibrate && error == null) samples.sortedBy { it.freq } else st.calibration,
                    message = error ?: if (calibrate) "Thru calibration stored (${samples.size} points)" else null,
                )
                onFinished?.invoke()
            }
        }
    }

    /** The microphone's level over CH1's drive amplitude; no phase. */
    private fun acoustic(s: SweepSample, mic: Double?): SweepSample {
        if (mic == null || s.ch1Volts <= 0) return s.copy(re = 0.0, im = 0.0, flags = s.flags or PhoneSweepMath.FLAG_NO_FRAME)
        var flags = (s.flags and PhoneSweepMath.FLAG_WEAK_CH2.inv()) or PhoneSweepMath.FLAG_NO_PHASE
        if (mic < 1e-5) flags = flags or PhoneSweepMath.FLAG_WEAK_CH2
        return SweepSample(s.freq, mic / s.ch1Volts, 0.0, s.ch1Volts, mic, flags)
    }

    private fun publish(samples: List<SweepSample>, calibrate: Boolean, step: Int, total: Int) {
        val st = _state.value
        _state.value = if (calibrate) st.copy(step = step, total = total) else st.copy(samples = samples.toList(), step = step, total = total)
    }

    /** Returns once the engine has sent everything queued before it (its controls run in order). */
    private suspend fun barrier() {
        withTimeoutOrNull(5000) {
            suspendCancellableCoroutine { cont -> engine.query("TIM:SCAL?") { if (cont.isActive) cont.resume(it) } }
        }
    }

    /**
     * [count] frames that started after [readyAt]: the first frame received after it may have
     * been requested earlier, so it is dropped. Frames must span the screen of [timeScale].
     */
    private suspend fun freshFrames(count: Int, readyAt: Long, timeScale: Double): List<Frame> {
        val out = ArrayList<Frame>()
        val timeout = 4000L + (count + 2) * (40 * timeScale * 1000).toLong()
        withTimeoutOrNull(timeout) {
            var last: Frame? = engine.frame.value
            var dropped = false
            while (out.size < count) {
                val fr = engine.frame.first { it != null && it !== last }!!
                last = fr
                if (fr.receivedAtMs < readyAt || fr.kind != FrameKind.WAVE) continue
                val t = fr.trace(1) ?: continue
                if (fr.trace(2) == null || t.count < 32 || t.count * t.dt < 8 * timeScale) continue
                if (!dropped) {
                    dropped = true
                    continue
                }
                out += fr
            }
        }
        return out
    }

    private suspend fun restore(s: Saved) {
        try {
            for (ch in 1..2) {
                s.ac[ch - 1]?.let { engine.setCoupling(ch, it) }
                s.scale[ch - 1]?.let { engine.setChannelScale(ch, it) }
                s.offset[ch - 1]?.let { engine.setChannelOffset(ch, it) }
            }
            s.timeScale?.let { engine.setTimeScale(it) }
            s.triggerSource?.let { engine.setTriggerSource(it) }
            s.triggerRising?.let { engine.setTriggerSlope(it) }
            s.triggerLevel?.let { engine.setTriggerLevel(it) }
            s.func?.takeIf { it.isNotBlank() && it != "NAN" }?.let { session.command("SOUR:FUNC $it") }
            s.freq?.toDoubleOrNull()?.let { session.operation("SOUR:FREQ ${Units.scpi(it)}", timeoutMs = 4000) }
            val wasOn = s.output?.trim()?.let { it == "1" || it.equals("ON", true) } ?: false
            if (!wasOn) session.operation("OUTP OFF", timeoutMs = 4000)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
}
