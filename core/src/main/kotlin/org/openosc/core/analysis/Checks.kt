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
    /** Channel offset in volts (the firmware allows ±4 divisions); null: the default for the coupling. */
    val offset: Double? = null,
    /** Normal sweep: only triggered frames (for pulses that come rarely, such as an injector at idle). */
    val normal: Boolean = false,
    /** CH2 too, with the same scale and offset (two supply rails). */
    val both: Boolean = false,
    /** CH2 with its own coupling, scale and offset (a second, different signal). */
    val ch2: Ch2Setup? = null,
)

data class Ch2Setup(val ac: Boolean, val voltsPerDiv: Double, val offset: Double)

/** How the checks are listed, so a job is found at a glance. */
enum class CheckGroup(val label: String) {
    SIGNALS("Signals and buses"),
    POWER("Power and mains"),
    PARTS("Parts, cables, motors and light"),
    CAR("Car and engine"),
}

enum class CheckKind(val title: String, val hint: String, val group: CheckGroup = CheckGroup.SIGNALS) {
    RIPPLE("Supply ripple", "CH1 on the supply output, AC coupled. Enter the nominal DC voltage.", CheckGroup.POWER),
    PWM("PWM, servo or fan signal", "CH1 on the signal. Recognises RC servo pulses and 4-pin fan PWM."),
    OSCILLATOR("Crystal or oscillator", "CH1 on the oscillator output (a 10× probe disturbs a crystal least). Enter the nominal frequency."),
    LOGIC("Logic levels", "CH1 on a digital signal. Pick the logic family to check levels, edges and ringing."),
    I2C(
        "I²C pull-ups and edges",
        "CH1 on SCL (or SDA) while the bus talks. Pick the supply. Checks the rise time against each bus mode and the low level; enter the pull-up to get the bus capacitance and the pull-up range that works.",
    ),
    AMP(
        "Audio amplifier distortion",
        "The generator's sine (1 kHz) into the amplifier: CH1 on its input, CH2 on its output across a dummy load or the speaker, grounds on the amplifier's ground (for a bridged output, use the minus side, never ground). Enter the output's peak voltage, e.g. 6, so it stays on the screen. Compares the output with the input and names crossover distortion, clipping or slew limiting, and checks the DC on the output.",
        group = CheckGroup.PARTS,
    ),
    BOUNCE("Switch or relay bounce", "CH1 on the contact with a pull-up. Arms a single capture on the falling edge; press the button."),
    CHARGING(
        "Car battery and alternator",
        "CH1 on the battery: probe tip on +, ground on −. Engine off: state of charge. Engine running: charging voltage and the alternator's ripple.",
        group = CheckGroup.CAR,
    ),
    CRANKING(
        "Car start and compression",
        "CH1 on the battery, then crank the engine: the capture starts on the dip. Shows the battery's dip, cranking speed and how even the cylinders compress. Enter the cylinder count to find a weak one.",
        group = CheckGroup.CAR,
    ),
    INJECTOR(
        "Fuel injector",
        "CH1 on the injector's control wire (the one the ECU switches to ground), with the 10× probe: the switch-off spike reaches 60–80 V. Engine idling or cranking.",
        group = CheckGroup.CAR,
    ),
    IGNITION(
        "Ignition coil (primary)",
        "CH1 on the coil's negative terminal (the wire the ECU or igniter switches to ground) with the 10× probe set to 10×: the firing spike reaches 200–400 V. Engine running or cranking. A coil-on-plug with a built-in igniter (a 5 V trigger wire) has no primary to probe.",
        group = CheckGroup.CAR,
    ),
    CAMCRANK(
        "Cam and crank timing",
        "CH1 on the crankshaft sensor (a trigger wheel with a gap, such as 60−2), CH2 on the camshaft sensor's signal wire, engine idling or cranking. Every cam edge gets its angle in crank degrees after the gap; enter the known-good angle for the engine to find a belt or chain that has jumped or stretched.",
        group = CheckGroup.CAR,
    ),
    LAMBDA(
        "Lambda (O2) sensor",
        "CH1 on the signal wire of a narrowband (zirconia) sensor, engine warm at about 2000 rpm. It should swing between below 0.2 and above 0.8 V, fast and about once a second or more.",
        group = CheckGroup.CAR,
    ),
    SPEED(
        "Speed sensor (rpm)",
        "CH1 on a Hall, optical or inductive pickup (a crankshaft sensor, an ABS wheel, a fan's tach wire). A trigger wheel like 60−2 is recognised by itself; otherwise enter the pulses per revolution.",
        group = CheckGroup.CAR,
    ),
    LIGHT(
        "Light flicker",
        "A photodiode or a small solar cell with a 1–10 kΩ resistor across it on CH1, facing the lamp (covered, it should read 0 V). Gives the flicker, the IEEE 1789 risk and the stroboscopic visibility (SVM). Set V/div so the trace fills the screen.",
        group = CheckGroup.PARTS,
    ),
    CABLE(
        "Cable length (TDR)",
        "The generator's square through a 50 Ω resistor into the cable; CH1 on the cable's input. The echo from the far end gives its length and whether it is open or shorted; the length is averaged over frames, and ETS (Display) gives finer steps.",
        group = CheckGroup.PARTS,
    ),
    COIL(
        "Coil saturation (pulse test)",
        "A logic-level MOSFET switches the coil across a supply; a 0.1 Ω shunt from its source to ground, CH1 across the shunt, the generator's pulses on the gate (with a freewheeling diode and a fuse on the supply). Enter the shunt and the supply, e.g. 0.1/12.",
        group = CheckGroup.PARTS,
    ),
    MOTOR(
        "Brushless motor (back-EMF)",
        "Motor off its controller. CH1 on phase A, CH2 on phase B, both grounds on phase C; spin it by hand or with a drill. Enter the magnet poles (14 for a 12N14P outrunner) for the rpm and KV. Shows whether the three windings are balanced.",
        group = CheckGroup.PARTS,
    ),
    MAINS(
        "Mains quality (transformer)",
        "Never put the probes on the mains: use a small mains transformer (an AC-output plug-in adapter, 9–12 V AC) on CH1 and enter its ratio, e.g. 230/12. Gives the frequency, voltage, crest factor and harmonics against EN 50160.",
        group = CheckGroup.POWER,
    ),
    BATTERY(
        "Battery internal resistance",
        "CH1 on the battery's own terminals (not on the load's wires). With the scope rolling, connect a known load resistor for a second or two, then disconnect it. Enter the resistor and the battery's voltage, e.g. 2.2/3.7.",
        group = CheckGroup.POWER,
    ),
    SWITCHER(
        "Switch-mode converter",
        "CH1 on the switch node of a buck or boost converter (where the switch, the diode and the inductor meet), the ground on the converter's ground with the probe's spring, not the long lead. Enter the input and output voltage, e.g. 12/5. Shows the switching frequency and duty, continuous or discontinuous current, skipped pulses and a control loop that oscillates.",
        group = CheckGroup.POWER,
    ),
    POWERUP(
        "Power-up of supply rails",
        "CH1 on the first rail and CH2 on a second one (optional), both grounds on the board's ground, then switch the board on: the capture starts as CH1 rises. Enter the rail voltages, e.g. 3.3/1.8, to check the levels too.",
        group = CheckGroup.POWER,
    ),
    POT(
        "Potentiometer or position sensor",
        "CH1 on the wiper (a throttle or pedal sensor's signal wire, a volume pot's middle pin) with the pot on its supply. With the scope rolling, turn it slowly from one end to the other and back a few times. Enter the supply, e.g. 5. Finds the spots where a worn track loses the wiper.",
        group = CheckGroup.PARTS,
    ),
    STEP(
        "RC step response",
        "CH1 on the capacitor of an RC (or a circuit's output) while a square wave drives it, such as the generator's. Enter R to get C (or L for an RL).",
        group = CheckGroup.PARTS,
    ),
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

    fun setup(kind: CheckKind, nominal: Double?, family: LogicFamily, rails: List<Double?> = emptyList()): CheckSetup = when (kind) {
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
        // Several clocks of a 100–400 kHz bus on screen.
        CheckKind.I2C -> CheckSetup(ac = false, voltsPerDiv = ceil125(family.supply / 4), secondsPerDiv = 5e-6, triggerLevel = family.supply / 2)
        CheckKind.LOGIC -> CheckSetup(ac = false, voltsPerDiv = ceil125(family.supply / 4), secondsPerDiv = 10e-6, triggerLevel = family.supply / 2)
        CheckKind.STEP -> CheckSetup(ac = false, voltsPerDiv = 1.0, secondsPerDiv = 1e-3, triggerLevel = 1.0, auto = true)
        // 2.4 µs on screen: a round trip of up to about 230 m of coax.
        CheckKind.CABLE -> CheckSetup(ac = false, voltsPerDiv = 0.5, secondsPerDiv = 200e-9, triggerLevel = 0.8, triggerPositionPercent = 10.0)
        // −10 to 70 V on screen, one pulse with its spike and the needle's bump; only triggered frames.
        CheckKind.INJECTOR -> CheckSetup(ac = false, voltsPerDiv = 10.0, secondsPerDiv = 1e-3, triggerLevel = 7.0, triggerRising = false, triggerPositionPercent = 20.0, offset = -30.0, normal = true)
        // 0–350 V on screen (0 V three divisions down), 5 ms of dwell before the spike and 5 ms of
        // spark and ringing after it; only triggered frames.
        CheckKind.IGNITION -> CheckSetup(ac = false, voltsPerDiv = 50.0, secondsPerDiv = 1e-3, triggerLevel = 100.0, offset = -150.0, normal = true)
        // 200 ms on screen: one and a half cam turns at idle. CH1 inductive (±8 V), CH2 a Hall
        // sensor from 0 V three divisions down to 14 V.
        CheckKind.CAMCRANK -> CheckSetup(
            ac = true, voltsPerDiv = 2.0, secondsPerDiv = 20e-3, triggerLevel = 0.0,
            ch2 = Ch2Setup(ac = false, voltsPerDiv = 2.0, offset = -6.0),
        )
        // 0 V three divisions down to above the supply; five seconds on screen, rolling.
        CheckKind.POT -> {
            val vdiv = ceil125((nominal ?: 5.0) * 1.1 / 7)
            CheckSetup(ac = false, voltsPerDiv = vdiv, secondsPerDiv = 0.5, triggerLevel = (nominal ?: 5.0) / 2, offset = -3 * vdiv)
        }
        // Five cycles of 1 kHz; the input at 0.5 V/div, the output DC coupled with its peak within 3.6 divisions.
        CheckKind.AMP -> CheckSetup(
            ac = true, voltsPerDiv = 0.5, secondsPerDiv = 0.5e-3, triggerLevel = 0.0,
            ch2 = Ch2Setup(ac = false, voltsPerDiv = ceil125((nominal ?: 10.0) / 3.6), offset = 0.0),
        )
        // 0–1.6 V and ten seconds on screen (rolling).
        CheckKind.LAMBDA -> CheckSetup(ac = false, voltsPerDiv = 0.2, secondsPerDiv = 1.0, triggerLevel = 0.45, offset = -0.8)
        // A few revolutions of a wheel at idle on screen.
        CheckKind.SPEED -> CheckSetup(ac = true, voltsPerDiv = 2.0, secondsPerDiv = 20e-3, triggerLevel = 0.0)
        // 0–16 V on screen: 2 V/div with the trace four divisions down.
        // 0–1.6 V on screen and ten periods of 100 Hz; AUTO sweep, so steady light shows too.
        CheckKind.LIGHT -> CheckSetup(ac = false, voltsPerDiv = 0.2, secondsPerDiv = 5e-3, triggerLevel = 0.4, offset = -0.8)
        CheckKind.CHARGING -> CheckSetup(ac = false, voltsPerDiv = 2.0, secondsPerDiv = 2e-3, triggerLevel = 13.0, offset = -8.0)
        CheckKind.CRANKING -> CheckSetup(
            ac = false, voltsPerDiv = 2.0, secondsPerDiv = 0.2, triggerLevel = 11.0, triggerRising = false,
            single = true, triggerPositionPercent = 10.0, offset = -8.0,
        )
        // 0–1.4 V across the shunt (14 A on 0.1 Ω), one 30 µs pulse in the first half of the screen.
        CheckKind.COIL -> CheckSetup(
            ac = false, voltsPerDiv = 0.2, secondsPerDiv = 5e-6, triggerLevel = 0.05,
            triggerPositionPercent = 10.0, normal = true,
        )
        // 100 ms on screen: a few cycles of a hand spin, dozens from a drill; ±4 V.
        CheckKind.MOTOR -> CheckSetup(ac = false, voltsPerDiv = 1.0, secondsPerDiv = 10e-3, triggerLevel = 0.0, offset = 0.0, both = true)
        // Ten cycles of 50 Hz on screen; the transformer's peak (17 V for 230/12) within four divisions.
        CheckKind.MAINS -> {
            val peak = 325.0 / (nominal ?: 19.17)
            CheckSetup(ac = true, voltsPerDiv = ceil125(peak * 1.15 / 4), secondsPerDiv = 20e-3, triggerLevel = 0.0)
        }
        // The battery fills the screen from 0 V four divisions down; 5 s on screen, rolling.
        CheckKind.BATTERY -> {
            val vdiv = ceil125((nominal ?: 4.2) * 1.05 / 8)
            CheckSetup(ac = false, voltsPerDiv = vdiv, secondsPerDiv = 0.5, triggerLevel = (nominal ?: 4.2) * 0.5, offset = -4 * vdiv)
        }
        // 0 V three divisions down, the input within the seven above; 200 µs on screen: a hundred
        // periods of 500 kHz, and a few of a control loop that oscillates at 10 kHz or more.
        CheckKind.SWITCHER -> {
            val vin = nominal ?: 12.0
            val vdiv = ceil125(vin * 1.1 / 7)
            CheckSetup(ac = false, voltsPerDiv = vdiv, secondsPerDiv = 20e-6, triggerLevel = vin / 2, offset = -3 * vdiv)
        }
        // 0 V three divisions down and room for the highest rail with 30 % overshoot; 10 ms on screen.
        CheckKind.POWERUP -> {
            val top = rails.filterNotNull().maxOrNull() ?: 5.0
            val vdiv = ceil125(top * 1.3 / 7)
            val first = rails.firstOrNull() ?: 3.3
            CheckSetup(
                ac = false, voltsPerDiv = vdiv, secondsPerDiv = 1e-3, triggerLevel = (0.3 * first).coerceAtLeast(vdiv * 0.2),
                single = true, triggerPositionPercent = 10.0, both = true,
            )
        }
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

    // ------------------------------------------------------------------ step response

    /** An exponential fitted to one edge: v(t) = final + (start − final)·e^(−t/τ). */
    data class StepFit(
        val tau: Double,
        val rising: Boolean,
        val startV: Double,
        val finalV: Double,
        /** How well ln|final − v| follows a straight line (1 = a perfect single pole). */
        val r2: Double,
        /** Overshoot past the final level, as a share of the step. */
        val overshoot: Double,
        /** The edge did not settle before the next one (still moving at the end). */
        val unsettled: Boolean,
    )

    /**
     * Fits the clearest edge in a trace: finds where it leaves the start level, takes the
     * settled level before the next edge as the final value, and fits ln|final − v| against
     * time between 10 % and 90 % of the step.
     */
    fun stepFit(v: FloatArray, dt: Double): StepFit? {
        val n = v.size
        if (n < 32) return null
        val sorted = v.sortedArray()
        val lo = sorted[(n * 0.03).toInt()].toDouble()
        val hi = sorted[(n * 0.97).toInt().coerceAtMost(n - 1)].toDouble()
        val span = hi - lo
        if (span <= 0 || span < 1e-4) return null
        // Edges with hysteresis (30 % / 70 %), so noise on a slow edge does not chatter.
        val upTh = lo + 0.7 * span
        val dnTh = lo + 0.3 * span
        val events = ArrayList<Int>() // sample index, negative for a falling edge (−index − 1)
        var state = if (v[0] >= upTh) 1 else if (v[0] <= dnTh) -1 else 0
        for (i in 1 until n) {
            if (state <= 0 && v[i] >= upTh) {
                events += i
                state = 1
            } else if (state >= 0 && v[i] <= dnTh) {
                events += -i - 1
                state = -1
            }
        }
        // Noise from successive differences (their median is 0.954 σ for white noise).
        val diffs = FloatArray(n - 1) { abs(v[it + 1] - v[it]) }
        diffs.sort()
        val sigma = diffs[diffs.size / 2] / 0.954
        val tol = (4 * sigma).coerceIn(0.003 * span, 0.05 * span)
        var best: StepFit? = null
        var bestLen = 0
        for ((j, e) in events.withIndex()) {
            val up = e >= 0
            val k = if (up) e else -e - 1
            val prev = if (j > 0) events[j - 1].let { if (it >= 0) it else -it - 1 } else 0
            val next = if (j + 1 < events.size) events[j + 1].let { if (it >= 0) it else -it - 1 } else n
            // The edge starts at the last sample still at its old level (its extreme since the
            // previous edge), and ends at the last sample at its new level before the next edge.
            val sign = if (up) 1f else -1f
            var old = v[prev] * sign
            for (i in prev..k) old = minOf(old, v[i] * sign)
            var a = k
            for (i in prev..k) if (v[i] * sign <= old + tol) a = i
            var stop = n
            if (next < n) {
                var top = v[k] * sign
                for (i in k until next) top = maxOf(top, v[i] * sign)
                for (i in k until next) if (v[i] * sign >= top - tol) stop = i + 1
            }
            val len = stop - a
            if (len > bestLen && len >= 16) {
                // The old level: the median of the samples just before the edge.
                val from = maxOf(prev, a - 16)
                val base = v.copyOfRange(from, a + 1).also { it.sort() }.let { it[it.size / 2].toDouble() }
                fit(v, a, stop, up, dt, span, base)?.let {
                    best = it
                    bestLen = len
                }
            }
        }
        return best
    }

    private fun fit(v: FloatArray, a: Int, b: Int, rising: Boolean, dt: Double, span: Double, base: Double): StepFit? {
        val len = b - a
        val tail = maxOf(3, len / 8)
        var tailMean = 0.0
        for (i in b - tail until b) tailMean += v[i]
        tailMean /= tail
        val start = base
        if (abs(tailMean - start) < 0.3 * span) return null
        // Still moving over the tail: the final value is a guess.
        val drift = abs(v[b - 1] - v[b - tail]) / abs(tailMean - start)
        // The tail sits a little short of the asymptote; a few rounds of fit-and-extrapolate fix that.
        var final = tailMean
        var tau = 0.0
        var r2 = 0.0
        val tc = (len - tail / 2.0) * dt
        repeat(4) {
            val step = final - start
            val xs = ArrayList<Double>()
            val ys = ArrayList<Double>()
            for (i in a until b) {
                val frac = (v[i] - start) / step
                if (frac in 0.1..0.9) {
                    xs += (i - a) * dt
                    ys += kotlin.math.ln(abs(final - v[i]))
                }
            }
            if (xs.size < 4) return null
            val mx = xs.average()
            val my = ys.average()
            var sxy = 0.0
            var sxx = 0.0
            var syy = 0.0
            for (i in xs.indices) {
                sxy += (xs[i] - mx) * (ys[i] - my)
                sxx += (xs[i] - mx) * (xs[i] - mx)
                syy += (ys[i] - my) * (ys[i] - my)
            }
            if (sxx <= 0 || sxy >= 0) return null
            tau = -sxx / sxy
            r2 = if (syy > 0) (sxy * sxy) / (sxx * syy) else 0.0
            val e = kotlin.math.exp(-tc / tau)
            if (e > 0.3) return@repeat
            final = (tailMean - start * e) / (1 - e)
        }
        var peak = 0.0
        for (i in a until b) {
            val past = (v[i] - final) * (if (rising) 1 else -1)
            if (past > peak) peak = past
        }
        return StepFit(tau, rising, start, final, r2, peak / abs(final - start), drift > 0.03)
    }

    /** The verdict for a step fit; [ohms] (optional) turns τ into C = τ/R and L = τ·R. */
    fun stepResult(f: StepFit?, ohms: Double?): CheckResult {
        if (f == null) return waiting("Waiting for a clear edge (a square wave into the RC).")
        val tr = 2.197 * f.tau
        val lines = buildList {
            add(CheckLine("Time constant τ", fmt(f.tau, "s", 3), if (f.r2 > 0.98) Verdict.GOOD else Verdict.INFO))
            add(CheckLine("Step", "${fmt(f.startV, "V")} → ${fmt(f.finalV, "V")}"))
            add(CheckLine("10–90 %", fmt(tr, "s", 3)))
            add(CheckLine("Bandwidth ≈", fmt(0.35 / tr, "Hz", 3)))
            add(CheckLine("Corner 1/(2πτ)", fmt(1 / (2 * Math.PI * f.tau), "Hz", 3)))
            add(CheckLine("Settles to 1 %", fmt(4.6 * f.tau, "s", 3)))
            if (ohms != null && ohms > 0) {
                add(CheckLine("C = τ/R", fmt(f.tau / ohms, "F", 3)))
                add(CheckLine("or L = τ·R", fmt(f.tau * ohms, "H", 3)))
            }
            add(CheckLine("Fit", "${"%.3f".format(f.r2)} (1 = single pole)"))
            if (f.overshoot > 0.03) add(CheckLine("Overshoot", "${"%.0f".format(f.overshoot * 100)} %", Verdict.WARN))
        }
        val (summary, verdict) = when {
            f.overshoot > 0.05 -> "Overshoot of ${"%.0f".format(f.overshoot * 100)} %: more than one pole (ringing), τ is a rough figure." to Verdict.WARN
            f.unsettled -> "The edge has not settled before the next one: use a slower square wave or time base." to Verdict.WARN
            f.r2 > 0.98 -> "Clean single-pole response, τ = ${fmt(f.tau, "s", 3)}." to Verdict.GOOD
            else -> "Not a clean exponential (fit ${"%.2f".format(f.r2)}): τ is approximate." to Verdict.INFO
        }
        return CheckResult(summary, verdict, lines)
    }

    private fun waiting(text: String = "Waiting for a signal…") = CheckResult(text, Verdict.INFO, emptyList())
}
