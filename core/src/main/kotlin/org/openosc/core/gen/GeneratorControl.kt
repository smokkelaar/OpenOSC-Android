package org.openosc.core.gen

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.openosc.core.proto.Parsers
import org.openosc.core.scope.Units
import org.openosc.core.scpi.ScpiSession

enum class GenShape(val scpi: String, val label: String) {
    SINE("SIN", "Sine"), SQUARE("SQU", "Square"), TRIANGLE("TRI", "Triangle"),
    HALF("HALF", "Half sine"), POSITIVE("POS", "Positive"), RAMP("RAMP", "Ramp");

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
)

/** The meter's signal generator: SOUR:FUNC, SOUR:FREQ, SOUR:VOLT, SOUR:PULS:DCYC and OUTP. */
class GeneratorControl(private val session: ScpiSession, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(GeneratorState())
    val state: StateFlow<GeneratorState> = _state

    fun refresh() {
        scope.launch {
            val shape = GenShape.parse(session.query("SOUR:FUNC?")) ?: _state.value.shape
            val freq = Parsers.num(session.query("SOUR:FREQ?")) ?: _state.value.frequency
            val amp = Parsers.num(session.query("SOUR:VOLT?"))
            val duty = Parsers.num(session.query("SOUR:PULS:DCYC?"))
            val out = Parsers.bool(session.query("OUTP?")) ?: false
            _state.value = GeneratorState(shape, freq, amp, duty, out)
        }
    }

    fun setShape(shape: GenShape) = set({ it.copy(shape = shape) }, "SOUR:FUNC ${shape.scpi}")

    fun setFrequency(hz: Double) = set({ it.copy(frequency = hz) }, "SOUR:FREQ ${Units.scpi(hz)}")

    fun setAmplitude(v: Double) = set({ it.copy(amplitude = v) }, "SOUR:VOLT ${Units.scpi(v)}")

    fun setDuty(pct: Double) = set({ it.copy(duty = pct) }, "SOUR:PULS:DCYC ${Units.scpi(pct)}")

    fun setOutput(on: Boolean) = set({ it.copy(output = on) }, "OUTP ${if (on) "ON" else "OFF"}")

    private fun set(change: (GeneratorState) -> GeneratorState, cmd: String) {
        _state.value = change(_state.value)
        scope.launch {
            session.command(cmd, checkError = true)
            refresh()
        }
    }
}
