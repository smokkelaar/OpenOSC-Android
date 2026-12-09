package org.openosc.core.analysis

import org.openosc.core.dsp.Measurement
import org.openosc.core.dsp.MeasurementSet
import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

enum class Verdict { GOOD, WARN, BAD, INFO }

data class CheckLine(val label: String, val value: String, val verdict: Verdict = Verdict.INFO)

data class CheckResult(val summary: String, val verdict: Verdict, val lines: List<CheckLine>)

/** How the scope is set up for a check (applied by the app through the engine). */
data class CheckSetup(
    val ac: Boolean,
    val voltsPerDiv: Double,
    val secondsPerDiv: Double,
    val triggerLevel: Double,
    val triggerRising: Boolean = true,
    val single: Boolean = false,
    val triggerPositionPercent: Double = 50.0,
    /** Let the meter's auto setup find the timebase and levels instead. */
    val auto: Boolean = false,
)

enum class CheckKind(val title: String, val hint: String) {
    RIPPLE("Supply ripple", "CH1 on the supply output, AC coupled. Enter the nominal DC voltage."),
    PWM("PWM, servo or fan signal", "CH1 on the signal. Recognises RC servo pulses and 4-pin fan PWM."),
    OSCILLATOR("Crystal or oscillator", "CH1 on the oscillator output (a 10× probe disturbs a crystal least). Enter the nominal frequency."),
    LOGIC("Logic levels", "CH1 on a digital signal. Pick the logic family to check levels, edges and ringing."),
    BOUNCE("Switch or relay bounce", "CH1 on the contact with a pull-up. Arms a single capture on the falling edge; press the button."),
}

enum class LogicFamily(val label: String, val supply: Double, val vohMin: Double, val volMax: Double) {
    LVCMOS33("3.3 V CMOS", 3.3, 2.4, 0.4),
    CMOS5("5 V CMOS", 5.0, 4.4, 0.5),
    TTL("5 V TTL", 5.0, 2.4, 0.4),
    LVCMOS18("1.8 V CMOS", 1.8, 1.35, 0.45),
}

/**
 * Guided measurements: a scope setup for a common job and a plain-language verdict computed
 * from the phone's measurements on every frame.
 */
object Checks {
    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)

    fun setup(kind: CheckKind, nominal: Double?, family: LogicFamily): CheckSetup = when (kind) {
        CheckKind.RIPPLE -> {
            // Ripple is usually 0.1–5 % of the output: start at about 1 % per division.
            val vdiv = ceil125(((nominal ?: 12.0) * 0.01).coerceAtLeast(0.01))
            CheckSetup(ac = true, voltsPerDiv = vdiv, secondsPerDiv = 5e-3, triggerLevel = 0.0)
        }
        // PWM spans 50 Hz servos to 25 kHz fans: the meter's auto setup finds the timebase.
        CheckKind.PWM -> CheckSetup(ac = false, voltsPerDiv = 2.0, secondsPerDiv = 5e-3, triggerLevel = 1.5, auto = true)
        CheckKind.OSCILLATOR -> if (nominal == null || nominal <= 0) {
            CheckSetup(ac = true, voltsPerDiv = 0.5, secondsPerDiv = 1e-6, triggerLevel = 0.0, auto = true)
        } else {
            CheckSetup(ac = true, voltsPerDiv = 0.5, secondsPerDiv = timeFor(nominal, 3.0), triggerLevel = 0.0)
        }
        CheckKind.LOGIC -> CheckSetup(ac = false, voltsPerDiv = ceil125(family.supply / 4), secondsPerDiv = 10e-6, triggerLevel = family.supply / 2)
        CheckKind.BOUNCE -> CheckSetup(
            ac = false, voltsPerDiv = ceil125(family.supply / 4), secondsPerDiv = 1e-3, triggerLevel = family.supply / 2,
            triggerRising = false, single = true, triggerPositionPercent = 10.0,
        )
    }

    /** The smallest 1-2-5 value at or above [v]. */
    fun ceil125(v: Double): Double {
        val decade = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(v)))
        val mant = v / decade
        return (doubleArrayOf(1.0, 2.0, 5.0, 10.0).first { it >= mant * 0.9999 }) * decade
    }

    /** A 1-2-5 time base showing about [periods] periods on 10 divisions. */
    fun timeFor(frequency: Double, periods: Double): Double {
        return ceil125(periods / (frequency * 10))
    }

    // ------------------------------------------------------------------ ripple

    fun ripple(m: MeasurementSet?, nominalDc: Double?): CheckResult {
        val vpp = m?.get(Measurement.VPP) ?: return waiting()
        val f = m[Measurement.FREQ]
        val lines = mutableListOf(CheckLine("Ripple", fmt(vpp, "Vpp")))
        val rms = m[Measurement.AC_RMS] ?: m[Measurement.RMS]
        rms?.let { lines += CheckLine("RMS", fmt(it, "V")) }
        var verdict = Verdict.INFO
        if (nominalDc != null && nominalDc > 0) {
            val pct = vpp / nominalDc * 100
            verdict = when {
                pct < 1 -> Verdict.GOOD
                pct < 5 -> Verdict.WARN
                else -> Verdict.BAD
            }
            lines += CheckLine("Of the output", "%.2f %%".format(pct), verdict)
        }
        val source = when {
            f == null -> "no clear repetition: noise or load steps"
            f in 45.0..65.0 -> "at the mains frequency: half-wave rectifier, or hum picked up"
            f in 90.0..130.0 -> "at twice the mains frequency: full-wave rectifier ripple (check the smoothing capacitor if large)"
            f > 10e3 -> "at ${fmt(f, "Hz")}: the switching frequency of a switch-mode supply"
            else -> "at ${fmt(f, "Hz")}"
        }
        f?.let { lines += CheckLine("Frequency", fmt(it, "Hz", 4)) }
        val summary = when (verdict) {
            Verdict.GOOD -> "Clean supply; ripple $source."
            Verdict.WARN -> "Noticeable ripple, $source."
            Verdict.BAD -> "High ripple, $source."
            else -> "Ripple $source. Enter the DC voltage for a verdict."
        }
        return CheckResult(summary, verdict, lines)
    }

    // ------------------------------------------------------------------ PWM

    fun pwm(m: MeasurementSet?): CheckResult {
        val f = m?.get(Measurement.FREQ) ?: return waiting("Waiting for a repeating signal…")
        val duty = m[Measurement.DUTY]
        val width = m[Measurement.POS_WIDTH]
        val top = m[Measurement.TOP]
        val base = m[Measurement.BASE]
        val lines = mutableListOf(
            CheckLine("Frequency", fmt(f, "Hz", 4)),
            CheckLine("Duty", duty?.let { "%.1f %%".format(it) } ?: "--"),
            CheckLine("High time", fmt(width, "s")),
        )
        if (top != null && base != null) lines += CheckLine("Levels", "${fmt(base, "V")} … ${fmt(top, "V")}")
        val level = top?.let { t ->
            when {
                t < 2.2 -> "1.8 V logic"
                t < 4.0 -> "3.3 V logic"
                t < 6.5 -> "5 V logic"
                t < 14.0 -> "12 V"
                else -> "${fmt(t, "V")} high level"
            }
        }
        // RC servo: 50 Hz (40–400 Hz digital), 0.5–2.5 ms pulses.
        if (width != null && f in 40.0..400.0 && width in 0.4e-3..2.6e-3) {
            val pos = ((width - 1e-3) / 1e-3 * 100).roundToInt()
            val ok = width in 0.9e-3..2.1e-3
            lines += CheckLine("Servo position", "$pos %  (1.0 ms = 0 %, 1.5 ms = centre, 2.0 ms = 100 %)", if (ok) Verdict.GOOD else Verdict.WARN)
            return CheckResult(
                "RC servo signal, ${"%.2f".format(width * 1e3)} ms pulses" + (level?.let { " at $it" } ?: "") + if (ok) "." else ": outside the usual 1–2 ms range.",
                if (ok) Verdict.GOOD else Verdict.WARN,
                lines,
            )
        }
        // 4-pin PC fan PWM: 25 kHz nominal (21–28 kHz allowed).
        if (f in 21e3..28e3 && duty != null) {
            lines += CheckLine("Fan speed command", "%.0f %%".format(duty))
            return CheckResult("PC fan PWM (25 kHz spec)" + (level?.let { " at $it" } ?: "") + ": fan asked for about ${"%.0f".format(duty)} % speed.", Verdict.GOOD, lines)
        }
        if (f in 15.0..250.0 && top != null && top > 1 && duty != null && duty in 45.0..55.0 && width != null) {
            // Fan tachometer: two pulses per revolution.
            val rpm = f * 60 / 2
            lines += CheckLine("If this is a fan tach", "%.0f rpm (2 pulses per turn)".format(rpm))
        }
        return CheckResult("PWM at ${fmt(f, "Hz", 3)}" + (duty?.let { ", ${"%.1f".format(it)} % duty" } ?: "") + (level?.let { ", $it" } ?: "") + ".", Verdict.INFO, lines)
    }

    // ------------------------------------------------------------------ oscillator

    fun oscillator(m: MeasurementSet?, nominal: Double?, insight: SignalInsight? = null): CheckResult {
        val vpp = m?.get(Measurement.VPP)
        val f = m?.get(Measurement.FREQ)
        if (m == null) return waiting()
        if (f == null || vpp == null || vpp < 0.02) {
            return CheckResult("Not oscillating (or too small to see): check the supply, load capacitors and the probe setting.", Verdict.BAD, listOfNotNull(vpp?.let { CheckLine("Amplitude", fmt(it, "Vpp")) }))
        }
        val lines = mutableListOf(CheckLine("Frequency", fmt(f, "Hz", 6)), CheckLine("Amplitude", fmt(vpp, "Vpp")))
        insight?.let { lines += CheckLine("Shape", it.kind.label) }
        if (nominal == null || nominal <= 0) return CheckResult("Oscillating at ${fmt(f, "Hz", 6)}.", Verdict.GOOD, lines)
        val ppm = (f / nominal - 1) * 1e6
        val ratio = f / nominal
        // Overtone crystals running on the fundamental, or a harmonic picked up.
        val harmonic = listOf(1.0 / 3, 1.0 / 5, 3.0, 5.0).firstOrNull { abs(ratio / it - 1) < 0.01 }
        val verdict = when {
            harmonic != null -> Verdict.BAD
            abs(ppm) <= 200 -> Verdict.GOOD
            abs(ppm) <= 2000 -> Verdict.WARN
            else -> Verdict.BAD
        }
        lines += CheckLine("Deviation", if (abs(ppm) < 10_000) "%+.0f ppm".format(ppm) else "%+.2f %%".format(ppm / 1e4), verdict)
        val summary = when {
            harmonic != null && harmonic < 1 -> "Running at 1/${(1 / harmonic).roundToInt()} of nominal: an overtone crystal on its fundamental."
            harmonic != null -> "Running at ${harmonic.roundToInt()}× nominal: an overtone, or the wrong load."
            verdict == Verdict.GOOD -> "On frequency within the scope's own accuracy (about ±100 ppm)."
            verdict == Verdict.WARN -> "Off by ${"%.0f".format(abs(ppm))} ppm: load capacitance or a pulling probe; try a 10× probe."
            else -> "Far from nominal: wrong crystal, or an RC oscillator."
        }
        return CheckResult(summary, verdict, lines)
    }

    // ------------------------------------------------------------------ logic levels

    fun logic(m: MeasurementSet?, family: LogicFamily): CheckResult {
        val top = m?.get(Measurement.TOP) ?: return waiting("Waiting for a digital signal…")
        val base = m[Measurement.BASE] ?: return waiting()
        val f = m[Measurement.FREQ]
        val rise = m[Measurement.RISE]
        val fall = m[Measurement.FALL]
        val over = m[Measurement.OVERSHOOT]
        val lines = mutableListOf<CheckLine>()
        val highOk = top >= family.vohMin && top <= family.supply * 1.1
        val lowOk = base <= family.volMax && base >= -0.3
        lines += CheckLine("High", "${fmt(top, "V")} (min ${fmt(family.vohMin, "V")})", if (highOk) Verdict.GOOD else Verdict.BAD)
        lines += CheckLine("Low", "${fmt(base, "V")} (max ${fmt(family.volMax, "V")})", if (lowOk) Verdict.GOOD else Verdict.BAD)
        f?.let { lines += CheckLine("Frequency", fmt(it, "Hz", 4)) }
        var edgeVerdict = Verdict.INFO
        if (rise != null && f != null) {
            val share = rise / (1 / f)
            edgeVerdict = if (share < 0.1) Verdict.GOOD else if (share < 0.25) Verdict.WARN else Verdict.BAD
            lines += CheckLine("Rise / fall", "${fmt(rise, "s")} / ${fmt(fall, "s")}", edgeVerdict)
        }
        var ringVerdict = Verdict.GOOD
        over?.let {
            ringVerdict = if (it < 15) Verdict.GOOD else if (it < 30) Verdict.WARN else Verdict.BAD
            lines += CheckLine("Overshoot", "%.0f %%".format(it), ringVerdict)
        }
        if (top > family.supply * 1.1) lines += CheckLine("Note", "High level above ${family.label}: wrong family, or a 5 V signal on a 3.3 V part?", Verdict.BAD)
        val worst = listOf(if (highOk) Verdict.GOOD else Verdict.BAD, if (lowOk) Verdict.GOOD else Verdict.BAD, edgeVerdict, ringVerdict).let { v ->
            when {
                Verdict.BAD in v -> Verdict.BAD
                Verdict.WARN in v -> Verdict.WARN
                else -> Verdict.GOOD
            }
        }
        val summary = when {
            !highOk && top < family.vohMin -> "High level too low for ${family.label}: weak driver, heavy load or a missing pull-up."
            !lowOk && base > family.volMax -> "Low level too high: ground bounce, a weak pull-down or bus contention."
            ringVerdict == Verdict.BAD -> "Strong ringing: add a series resistor near the driver or use the probe's short ground spring."
            edgeVerdict == Verdict.BAD -> "Slow edges for this rate: too much capacitance, or a pull-up that is too weak (I²C?)."
            worst == Verdict.GOOD -> "Valid ${family.label} levels with clean edges."
            else -> "Usable, but marginal; see the lines below."
        }
        return CheckResult(summary, worst, lines)
    }

    // ------------------------------------------------------------------ bounce

    data class Bounce(val transitions: Int, val durationS: Double, val firstS: Double?, val lastS: Double?)

    /** Crossings of [threshold] (with 10 % hysteresis of [span]) in a single capture. */
    fun bounce(v: FloatArray, t0: Double, dt: Double, threshold: Double, span: Double): Bounce {
        val hyst = 0.1 * span
        var state: Boolean? = null
        var count = 0
        var first: Double? = null
        var last: Double? = null
        for (k in v.indices) {
            val x = v[k]
            val next = when {
                x > threshold + hyst -> true
                x < threshold - hyst -> false
                else -> state
            }
            if (state != null && next != null && next != state) {
                count++
                val t = t0 + k * dt
                if (first == null) first = t
                last = t
            }
            if (next != null) state = next
        }
        return Bounce(count, if (first != null && last != null) last - first else 0.0, first, last)
    }

    fun bounceResult(b: Bounce?, captured: Boolean): CheckResult {
        if (!captured || b == null) return CheckResult("Armed: press the button or switch the relay.", Verdict.INFO, emptyList())
        if (b.transitions == 0) return CheckResult("No edge in this capture: check the trigger level and the pull-up.", Verdict.WARN, emptyList())
        val bounces = (b.transitions - 1).coerceAtLeast(0)
        val lines = listOf(
            CheckLine("Edges", b.transitions.toString()),
            CheckLine("Bounce time", if (bounces == 0) "none" else Units.format(b.durationS, "s", 3)),
            CheckLine("Debounce for", if (bounces == 0) "a few ms is plenty" else "at least ${debounceMs(b.durationS)} ms"),
        )
        val verdict = when {
            bounces == 0 -> Verdict.GOOD
            b.durationS < 5e-3 -> Verdict.WARN
            else -> Verdict.BAD
        }
        val summary = when (verdict) {
            Verdict.GOOD -> "One clean edge: no bounce."
            Verdict.WARN -> "$bounces bounce${if (bounces == 1) "" else "s"} over ${Units.format(b.durationS, "s", 2)}: normal for a mechanical contact."
            else -> "Long bounce (${Units.format(b.durationS, "s", 2)}): worn contact, or debounce generously."
        }
        return CheckResult(summary, verdict, lines)
    }

    /** Twice the measured bounce, rounded up to a whole millisecond, at least 5 ms. */
    fun debounceMs(durationS: Double): Int = maxOf(5, ceil(durationS * 2e3).toInt())

    private fun waiting(text: String = "Waiting for a signal…") = CheckResult(text, Verdict.INFO, emptyList())
}
