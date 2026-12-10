package org.openosc.core.gen

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.openosc.core.proto.Parsers
import org.openosc.core.scope.Units
import org.openosc.core.scpi.InOrder
import org.openosc.core.scpi.ScpiSession

enum class GenShape(val scpi: String, val label: String) {
    SINE("SIN", "Sine"), SQUARE("SQU", "Square"), TRIANGLE("TRI", "Triangle"),
    HALF("HALF", "Half sine"), POSITIVE("POS", "Positive"), RAMP("RAMP", "Ramp"), ARB("ARB", "Arbitrary");

    companion object {
        fun parse(s: String?): GenShape? = entries.firstOrNull { it.scpi == s?.trim()?.uppercase() }
    }
}

data class GeneratorState(
    val shape: GenShape = GenShape.SINE,
    val frequency: Double = 1000.0,
    val amplitude: Double? = null,
    val duty: Double? = null,
    val output: Boolean = false,
    /** ZT703S output level preset: DED, LOW, HIGH or CUST (null on the ZT706S, which sets volts). */
    val level: String? = null,
)

/**
 * The meter's signal generator: SOUR:FUNC, SOUR:FREQ, SOUR:PULS:DCYC and OUTP, plus the level:
 * the ZT703S's DAC presets (SOUR:LEV:PROF, `GEN=DAC` in SYST:CAP?) or the ZT706S module's volts
 * (SOUR:VOLT, `GEN=SERIAL`). The firmware refuses the other model's command with -241.
 */
class GeneratorControl(private val session: ScpiSession, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(GeneratorState())
    val state: StateFlow<GeneratorState> = _state

    private val _hasAmplitude = MutableStateFlow<Boolean?>(null)

    /** True when the generator sets its amplitude in volts (ZT706S); null until known. */
    val hasAmplitude: StateFlow<Boolean?> = _hasAmplitude

    private val _message = MutableStateFlow<String?>(null)

    /** Why the last setting was not taken (the meter keeps what it had), or null. */
    val message: StateFlow<String?> = _message

    /** The settings reach the meter in the order they were made. */
    private val settings = InOrder(scope) { _message.value = it.message }

    private suspend fun amplitudeInVolts(): Boolean {
        _hasAmplitude.value?.let { return it }
        val cap = session.query("SYST:CAP?") ?: return false
        val gen = Regex("(?:^|,)GEN=([A-Z]+)").find(cap.uppercase())?.groupValues?.get(1)
        // Firmware before GEN= in SYST:CAP?: the ZT703S is the DAC one.
        val volts = gen?.let { it != "DAC" } ?: !Regex("MODEL=[^,]*703").containsMatchIn(cap.uppercase())
        _hasAmplitude.value = volts
        return volts
    }

    fun refresh() {
        scope.launch { refreshNow() }
    }

    private suspend fun refreshNow() {
        val volts = amplitudeInVolts()
        val shape = GenShape.parse(session.query("SOUR:FUNC?")) ?: _state.value.shape
        val freq = Parsers.num(session.query("SOUR:FREQ?")) ?: _state.value.frequency
        val amp = if (volts) Parsers.num(session.query("SOUR:VOLT?")) else null
        val level = if (volts) null else levelName(session.query("SOUR:LEV:PROF?"))
        val duty = Parsers.num(session.query("SOUR:PULS:DCYC?"))
        val out = Parsers.bool(session.query("OUTP?")) ?: false
        _state.value = GeneratorState(shape, freq, amp, duty, out, level)
    }

    fun setShape(shape: GenShape) = set({ it.copy(shape = shape) }, "SOUR:FUNC ${shape.scpi}")

    fun setFrequency(hz: Double) = set({ it.copy(frequency = hz) }, "SOUR:FREQ ${Units.scpi(hz)}")

    fun setAmplitude(v: Double) = set({ it.copy(amplitude = v) }, "SOUR:VOLT ${Units.scpi(v)}")

    fun setDuty(pct: Double) = set({ it.copy(duty = pct) }, "SOUR:PULS:DCYC ${Units.scpi(pct)}")

    fun setOutput(on: Boolean) = set({ it.copy(output = on) }, "OUTP ${if (on) "ON" else "OFF"}")

    /** ZT703S output level preset: DED (dedicated), LOW, HIGH or CUST (custom DAC codes). */
    fun setLevelProfile(profile: String) = set({ it.copy(level = profile) }, "SOUR:LEV:PROF $profile")

    private val _arbMessage = MutableStateFlow<String?>(null)

    /** The outcome of the last arbitrary waveform upload. */
    val arbMessage: StateFlow<String?> = _arbMessage

    /**
     * Loads [codes] (0–4095 each) as the arbitrary waveform and plays it at [frequency]
     * (repetitions per second). The output is switched off for the upload and back on when
     * it was on, or when [play] asks for it.
     */
    fun loadArb(codes: IntArray, frequency: Double, play: Boolean = true) {
        scope.launch {
            val wasOn = _state.value.output
            _arbMessage.value = "Uploading ${codes.size} points…"
            val errs = session.commandBlock("SOUR:ARB:DATA", Arb.payload(codes), before = listOf("OUTP OFF"))
            if (errs.isNotEmpty()) {
                _arbMessage.value = "Not loaded: ${errs.first()}"
                if (wasOn) session.command("OUTP ON")
                refresh()
                return@launch
            }
            val more = session.commandResult("SOUR:FUNC ARB") + session.commandResult("SOUR:FREQ ${Units.scpi(frequency)}")
            if (wasOn || play) session.command("OUTP ON", checkError = true)
            _arbMessage.value = if (more.isEmpty()) "Playing ${codes.size} points at ${Units.format(frequency, "Hz", 4)}" else "Loaded, but: ${more.first()}"
            refresh()
        }
    }

    private val fastFrequency = MutableStateFlow<Double?>(null)
    private var fastJob: Job? = null

    /**
     * Sets the frequency without reading the state back; when values come faster than the
     * meter takes them, only the newest is sent. For sliders and the servo tester's sweep.
     */
    fun setFrequencyFast(hz: Double) {
        _state.value = _state.value.copy(frequency = hz)
        if (fastJob == null) {
            fastJob = scope.launch {
                fastFrequency.collect { f -> if (f != null) session.command("SOUR:FREQ ${Units.scpi(f)}") }
            }
        }
        fastFrequency.value = hz
    }

    private var servoJob: Job? = null
    private val _servoSweep = MutableStateFlow(false)

    /** True while the servo tester swings between 1 and 2 ms. */
    val servoSweep: StateFlow<Boolean> = _servoSweep

    /** Loads the servo tester's pulse table and starts it at [width] seconds. */
    fun startServo(width: Double = ServoTester.CENTRE) {
        stopServoSweep()
        loadArb(ServoTester.table(), ServoTester.frequencyFor(width), play = true)
    }

    /** Swings the servo between 1 and 2 ms, a full swing every [period] seconds, until stopped. */
    fun startServoSweep(period: Double = 4.0) {
        stopServoSweep()
        _servoSweep.value = true
        servoJob = scope.launch {
            val start = System.nanoTime()
            while (true) {
                val t = (System.nanoTime() - start) / 1e9
                setFrequencyFast(ServoTester.frequencyFor(ServoTester.sweepWidth(t, period)))
                delay(40)
            }
        }
    }

    fun stopServoSweep() {
        servoJob?.cancel()
        servoJob = null
        _servoSweep.value = false
    }

    private var sweepJob: Job? = null
    private val _sweep = MutableStateFlow<SweepProgress?>(null)

    /** The phone-driven frequency sweep in progress, or null. */
    val sweep: StateFlow<SweepProgress?> = _sweep

    /**
     * Steps the generator from [f1] to [f2] in [steps] steps over [seconds], logarithmically
     * or linearly, and optionally back again. Watch the response on the scope while it runs.
     */
    fun startSweep(f1: Double, f2: Double, seconds: Double, steps: Int = 100, log: Boolean = true, repeat: Boolean = false) {
        stopSweep()
        val n = steps.coerceIn(2, 2000)
        val dwell = (seconds * 1000 / n).toLong().coerceAtLeast(20)
        sweepJob = scope.launch {
            if (!_state.value.output) setOutput(true)
            do {
                for (i in 0 until n) {
                    val f = sweepFrequency(f1, f2, i, n, log)
                    _state.value = _state.value.copy(frequency = f)
                    _sweep.value = SweepProgress(f, i + 1, n)
                    session.command("SOUR:FREQ ${Units.scpi(f)}")
                    delay(dwell)
                }
            } while (repeat)
            _sweep.value = null
            refresh()
        }
    }

    fun stopSweep() {
        sweepJob?.cancel()
        sweepJob = null
        if (_sweep.value != null) {
            _sweep.value = null
            refresh()
        }
    }

    private fun set(change: (GeneratorState) -> GeneratorState, cmd: String) {
        val before = _state.value // As the meter has it once the settings before this one are in.
        _state.value = change(before)
        settings.submit {
            val errs = session.commandResult(cmd)
            _message.value = errs.firstOrNull()?.let { refusal(cmd, it, before) }
            refreshNow()
        }
    }

    companion object {
        /** SOUR:LEV:PROF? answers Dedicated, Low, High or Custom. */
        fun levelName(reply: String?): String? {
            val u = reply?.trim()?.trim('"')?.uppercase() ?: return null
            return listOf("DED", "LOW", "HIGH", "CUST").firstOrNull { u.startsWith(it) }
        }

        /** A refused setting in plain words; the meter keeps what it had. */
        fun refusal(cmd: String, error: String, before: GeneratorState): String {
            val code = error.substringBefore(',').trim().toIntOrNull()
            val what = when {
                cmd.startsWith("SOUR:FREQ") -> "That frequency is outside what the generator plays as ${before.shape.label.lowercase()}"
                cmd.startsWith("SOUR:FUNC") -> "The generator cannot switch to that waveform at ${Units.format(before.frequency, "Hz", 4)}"
                cmd.startsWith("SOUR:PULS") -> "That duty cycle is outside what this frequency allows"
                cmd.startsWith("SOUR:VOLT") -> "That amplitude is outside what this waveform and frequency allow"
                cmd.startsWith("SOUR:LEV") -> "The meter did not take that output level"
                cmd.startsWith("OUTP") -> "The meter did not switch the output"
                else -> "The meter refused $cmd"
            }
            val why = when (code) {
                -221 -> " with the other settings as they are"
                -241 -> " (this model has no such control)"
                else -> ""
            }
            return "$what$why. It kept its setting ($error)."
        }
    }
}

data class SweepProgress(val frequency: Double, val step: Int, val steps: Int)

/** Frequency of step [i] of [n] between [f1] and [f2]. */
fun sweepFrequency(f1: Double, f2: Double, i: Int, n: Int, log: Boolean): Double {
    val t = if (n <= 1) 0.0 else i.toDouble() / (n - 1)
    return if (log && f1 > 0 && f2 > 0) f1 * Math.pow(f2 / f1, t) else f1 + (f2 - f1) * t
}
