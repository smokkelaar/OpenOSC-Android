package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * An audio amplifier's input (CH1) against its output (CH2) with a sine from the generator. The
 * output's harmonics are compared with the input's own, scaled by the amplifier's gain and delay,
 * so the generator's distortion is not blamed on the amplifier. Where in the cycle the added
 * distortion sits names its cause: around the zero crossings with the output too small it is
 * crossover distortion (the output stage's bias is too low), around the zero crossings with the
 * output late it is slew-rate limiting, at the peaks it is clipping. The DC on the output, which
 * heats a loudspeaker's voice coil, is checked too.
 */
object AmpDistortion {
    enum class Cause(val label: String) {
        NONE("none to speak of"),
        CROSSOVER("crossover distortion"),
        SLEW("slew-rate limiting"),
        CLIPPING("clipping"),
        OTHER("spread over the cycle"),
    }

    data class Result(
        val frequency: Double,
        val gain: Double,
        val phaseDeg: Double,
        val inverting: Boolean,
        /** Harmonics 2 and up over the fundamental, of the input and of the output. */
        val thdIn: Double,
        val thdOut: Double,
        /** Harmonics the amplifier added (output minus the input's scaled ones) over the fundamental. */
        val added: Double,
        /** What the scope's noise and steps allow on that figure. */
        val floor: Double,
        val cause: Cause,
        val dc: Double,
        val outPeakPos: Double,
        val outPeakNeg: Double,
        val cycles: Int,
    )

    private class Phasor(val re: Double, val im: Double) {
        val abs get() = hypot(re, im)
        val arg get() = atan2(im, re)
        operator fun minus(o: Phasor) = Phasor(re - o.re, im - o.im)
        fun times(m: Double, ph: Double) = Phasor(m * (re * cos(ph) - im * sin(ph)), m * (re * sin(ph) + im * cos(ph)))
    }

    fun analyze(input: FloatArray?, output: FloatArray?, dt: Double): Result? {
        if (input == null || output == null || dt <= 0) return null
        val n = min(input.size, output.size)
        if (n < 200) return null
        val a = DoubleArray(n) { input[it].toDouble() }
        val b = DoubleArray(n) { output[it].toDouble() }
        val meanA = a.average()
        // Rising crossings of the input's mean, with hysteresis: whole cycles to analyse.
        val sortedA = a.sortedArray()
        val spanA = sortedA[(n * 0.98).toInt().coerceAtMost(n - 1)] - sortedA[(n * 0.02).toInt()]
        if (spanA <= 0.02) return null
        val h = 0.1 * spanA
        val ups = ArrayList<Double>()
        var armed = a[0] < meanA - h
        for (i in 1 until n) {
            if (!armed && a[i] < meanA - h) armed = true
            if (armed && a[i] >= meanA + h) {
                var k = i
                while (k > 1 && a[k - 1] >= meanA) k--
                val f = (meanA - a[k - 1]) / (a[k] - a[k - 1])
                ups += (k - 1 + f.coerceIn(0.0, 1.0))
                armed = false
            }
        }
        if (ups.size < 3) return null
        val cycles = ups.size - 1
        val i0 = kotlin.math.ceil(ups.first()).toInt()
        val samplesPerCycle = (ups.last() - ups.first()) / cycles
        val i1 = (ups.first() + cycles * samplesPerCycle).toInt().coerceAtMost(n)
        val m = i1 - i0
        if (samplesPerCycle < 8 || m < 32) return null
        val w = 2 * PI / samplesPerCycle
        val maxK = min(30, (samplesPerCycle / 2.5).toInt()).coerceAtLeast(2)
        fun phasor(x: DoubleArray, k: Int): Phasor {
            var re = 0.0
            var im = 0.0
            for (j in i0 until i1) {
                val ph = k * w * (j - i0)
                re += x[j] * cos(ph)
                im -= x[j] * sin(ph)
            }
            return Phasor(2 * re / m, 2 * im / m)
        }
        val ak = (1..maxK).map { phasor(a, it) }
        val bk = (1..maxK).map { phasor(b, it) }
        val a1 = ak[0]
        val b1 = bk[0]
        if (a1.abs <= 0 || b1.abs <= 1e-6) return null
        val gain = b1.abs / a1.abs
        var phase = b1.arg - a1.arg
        while (phase > PI) phase -= 2 * PI
        while (phase <= -PI) phase += 2 * PI
        val inverting = abs(phase) > PI / 2
        // The delay's phase at the fundamental, without the inversion.
        var delayPh = if (inverting) phase - PI * sign(phase) else phase
        if (inverting && phase == 0.0) delayPh = 0.0
        val polarity = if (inverting) -1.0 else 1.0
        var sumIn = 0.0
        var sumOut = 0.0
        var sumAdd = 0.0
        for (k in 2..maxK) {
            val expected = ak[k - 1].times(polarity * gain, k * delayPh)
            val d = bk[k - 1] - expected
            sumIn += ak[k - 1].abs * ak[k - 1].abs
            sumOut += bk[k - 1].abs * bk[k - 1].abs
            sumAdd += d.abs * d.abs
        }
        val thdIn = sqrt(sumIn) / a1.abs
        val thdOut = sqrt(sumOut) / b1.abs
        val addedThd = sqrt(sumAdd) / b1.abs
        // The floor: the scope's noise and steps on CH2, averaged over m samples per harmonic.
        val dcB = (i0 until i1).sumOf { b[it] } / m
        var resid2 = 0.0
        for (j in i0 until i1) {
            var y = dcB
            for (k in 1..maxK) {
                val p = bk[k - 1]
                y += p.abs * cos(k * w * (j - i0) + p.arg)
            }
            resid2 += (b[j] - y) * (b[j] - y)
        }
        val sortedB = b.copyOfRange(i0, i1).sortedArray()
        var lsb = Double.MAX_VALUE
        for (i in 1 until sortedB.size) {
            val g = sortedB[i] - sortedB[i - 1]
            if (g > 1e-6 && g < lsb) lsb = g
        }
        if (lsb == Double.MAX_VALUE) lsb = 0.0
        val sigma = max(sqrt(resid2 / m), lsb / sqrt(12.0))
        val floor = 3 * sigma * sqrt(2.0 / m) * sqrt((maxK - 1).toDouble()) / b1.abs

        // Where the added distortion sits, from the raw error against the ideal output (its own
        // fundamental plus the input's harmonics scaled by the gain), by the ideal's phase θ
        // (ideal ≈ |B1|·cos θ). Mean signed errors: near the zero crossings (very near, and a bit
        // further out), along the slope there, and at the peaks.
        val expected = (2..maxK).map { k -> ak[k - 1].times(polarity * gain, k * delayPh) }
        var nearSum = 0.0
        var nearCount = 0
        var outSum = 0.0
        var outCount = 0
        var slopeSum = 0.0
        var slopeCount = 0
        var peakSum = 0.0
        var peakCount = 0
        for (j in i0 until i1) {
            val th = w * (j - i0) + b1.arg
            var y = dcB + b1.abs * cos(th)
            for (k in 2..maxK) {
                val p = expected[k - 2]
                y += p.abs * cos(k * w * (j - i0) + p.arg)
            }
            val r = b[j] - y
            val c = cos(th)
            val ac = abs(c)
            if (ac < 0.1) {
                nearSum += r * sign(c)
                nearCount++
            } else if (ac in 0.2..0.35) {
                outSum += r * sign(c)
                outCount++
            }
            if (ac < 0.35) {
                slopeSum += r * sign(-sin(th))
                slopeCount++
            } else if (ac > 0.9) {
                peakSum += r * sign(c)
                peakCount++
            }
        }
        val zNear = if (nearCount > 0) nearSum / nearCount else 0.0
        val zOut = if (outCount > 0) outSum / outCount else 0.0
        val zSl = if (slopeCount > 0) slopeSum / slopeCount else 0.0
        val pIn = if (peakCount > 0) peakSum / peakCount else 0.0
        val cause = if (addedThd < max(0.003, 2 * floor)) {
            Cause.NONE
        } else {
            when {
                // Clipping flattens the peaks.
                pIn < 0 && abs(pIn) >= max(abs(zOut), abs(zSl)) -> Cause.CLIPPING
                // Too small near the zero crossings: a dead band (crossover) is too small right at
                // the crossing already; a slew limit's error starts at zero there and grows.
                zOut < 0 -> if (zNear / zOut > 0.45) Cause.CROSSOVER else Cause.SLEW
                zSl < 0 -> Cause.SLEW
                else -> Cause.OTHER
            }
        }
        return Result(
            frequency = 1.0 / (samplesPerCycle * dt),
            gain = gain,
            phaseDeg = Math.toDegrees(phase),
            inverting = inverting,
            thdIn = thdIn,
            thdOut = thdOut,
            added = addedThd,
            floor = floor,
            cause = cause,
            dc = dcB,
            outPeakPos = sortedB.last(),
            outPeakNeg = sortedB.first(),
            cycles = cycles,
        )
    }

    fun check(input: FloatArray?, output: FloatArray?, dt: Double, dcCoupled: Boolean = true): CheckResult {
        val r = analyze(input, output, dt)
            ?: return CheckResult(
                "Waiting for a sine on CH1 (the amplifier's input) and the output on CH2. Turn the generator on.",
                Verdict.INFO, emptyList(),
            )
        val lines = ArrayList<CheckLine>()
        val issues = ArrayList<Pair<Verdict, String>>()
        lines += CheckLine("Frequency", Units.format(r.frequency, "Hz", 4))
        lines += CheckLine(
            "Gain",
            "%.2f× (%.1f dB)%s, phase %+.0f°".format(r.gain, 20 * log10(r.gain), if (r.inverting) ", inverting" else "", r.phaseDeg),
        )
        lines += CheckLine("Output peaks", "${Units.format(r.outPeakNeg, "V")} … ${Units.format(r.outPeakPos, "V")}")
        lines += CheckLine("Input THD (generator)", "%.2f %%".format(r.thdIn * 100))
        lines += CheckLine("Output THD", "%.2f %%".format(r.thdOut * 100))
        val addV = when {
            r.added < 0.01 -> Verdict.GOOD
            r.added < 0.03 -> Verdict.WARN
            else -> Verdict.BAD
        }
        val floorNote = if (r.added < 2 * r.floor) " (at the scope's floor)" else ""
        lines += CheckLine("Added by the amplifier", "%.2f %%".format(r.added * 100) + floorNote, addV)
        lines += CheckLine("Where", r.cause.label, if (r.cause == Cause.NONE) Verdict.GOOD else addV)
        if (addV != Verdict.GOOD) {
            val why = when (r.cause) {
                Cause.CROSSOVER -> "crossover distortion: the output stage's bias is too low (a bias trimmer, a failed bias diode or Vbe multiplier, or an output transistor)"
                Cause.SLEW -> "slew-rate limiting: the output cannot follow the sine near its zero crossings; lower the frequency or the level, or the amplifier is faulty"
                Cause.CLIPPING -> "the output clips at its peaks: turn the input down, or the supply sags under load"
                else -> "distortion spread over the whole cycle: a fault in the amplifier, or the load is too heavy"
            }
            issues += addV to why
        }
        if (dcCoupled) {
            val dv = when {
                abs(r.dc) > 0.2 -> Verdict.BAD
                abs(r.dc) > 0.05 -> Verdict.WARN
                else -> Verdict.GOOD
            }
            lines += CheckLine("DC on the output", Units.format(r.dc, "V"), dv)
            if (dv != Verdict.GOOD) issues += dv to "DC on the output (${Units.format(r.dc, "V")}): a failing output stage or a leaky coupling capacitor; it heats a loudspeaker's voice coil"
        }
        val worst = issues.maxByOrNull { it.first.ordinal }
        val summary = worst?.second?.replaceFirstChar { it.uppercase() }?.plus(".")
            ?: "Clean amplifier: %.1f dB gain, it adds %.2f %% distortion.".format(20 * log10(r.gain), r.added * 100)
        return CheckResult(summary, worst?.first ?: Verdict.GOOD, lines)
    }

    /**
     * The demo amplifier on CH2 (DEMO:AMP): 6× gain from the demo's 1 V sine on CH1, 20 µs late.
     * XOVER has a dead band of 60 mV at the input, CLIP clips at ±5.2 V, DC adds 250 mV.
     */
    fun demoOut(kind: String, delayedInput: Double): Double {
        val x = delayedInput
        return when (kind) {
            "XOVER" -> 6.0 * sign(x) * max(0.0, abs(x) - 0.06)
            "CLIP" -> (6.0 * x).coerceIn(-5.2, 5.2)
            "DC" -> 6.0 * x + 0.25
            else -> 6.0 * x
        }
    }
}
