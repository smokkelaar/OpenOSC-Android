package org.openosc.core.dmm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.openosc.core.proto.Parsers
import org.openosc.core.scpi.ScpiSession

enum class MeterFunction(val label: String, val unit: String, val configure: String, val names: Set<String>) {
    VDC("V DC", "V", "DMM:CONF:VOLT:DC", setOf("VOLT", "MVOLT")),
    VAC("V AC", "V", "DMM:CONF:VOLT:AC", setOf("VOLT AC", "MVOLT AC")),
    ADC("A DC", "A", "DMM:CONF:CURR:DC", setOf("CURR", "MCURR", "LOOP")),
    AAC("A AC", "A", "DMM:CONF:CURR:AC", setOf("CURR AC", "MCURR AC")),
    OHM("Ω", "Ω", "DMM:CONF:RES", setOf("RES")),
    CONT("Continuity", "Ω", "DMM:CONF:CONT", setOf("CONT")),
    DIODE("Diode", "V", "DMM:CONF:DIOD", setOf("DIOD")),
    CAP("Capacitance", "F", "DMM:CONF:CAP", setOf("CAP")),
    TEMP("Temperature", "°C", "DMM:CONF:TEMP", setOf("TEMP")),
    ;

    companion object {
        fun fromName(name: String?): MeterFunction? {
            val n = name?.trim()?.trim('"')?.uppercase() ?: return null
            return entries.firstOrNull { n in it.names }
        }
    }
}

data class MeterReading(
    val function: MeterFunction?,
    val value: Double?,
    val overload: Boolean,
    val atMs: Long = System.currentTimeMillis(),
)

/**
 * Multimeter over the same session as the scope. The firmware's parallel mode
 * (`SYST:PAR ON`) serves the scope, the DMM and the generator together; the `DMM:` prefix
 * reaches the meter from the scope profile.
 */
class MeterControl(private val session: ScpiSession, private val scope: CoroutineScope) {
    private val _reading = MutableStateFlow<MeterReading?>(null)
    private val _history = MutableStateFlow<List<Double>>(emptyList())
    private val _error = MutableStateFlow<String?>(null)
    val reading: StateFlow<MeterReading?> = _reading
    val history: StateFlow<List<Double>> = _history
    val error: StateFlow<String?> = _error
    private var job: Job? = null

    fun start(intervalMs: Long = 250) {
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                session.command("SYST:PAR ON", checkError = true)
                while (isActive) {
                    val fn = MeterFunction.fromName(session.query("DMM:FUNC?"))
                    val raw = session.query("DMM:MEAS?")
                    val v = Parsers.num(raw)
                    val overload = v != null && v >= 1e9
                    _reading.value = MeterReading(fn, if (overload) null else v, overload)
                    if (v != null && !overload) _history.value = (_history.value + v).takeLast(600)
                    // A refused operation's message stays until the next operation.
                    if (raw == null) _error.value = NO_READING else if (_error.value == NO_READING) _error.value = null
                    delay(intervalMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.message
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun select(fn: MeterFunction) {
        if (fn == MeterFunction.TEMP) {
            // The firmware selects every function but temperature by remote (FunctionSelector
            // refuses it with -221): the thermocouple position is set at the meter.
            _error.value = "Set temperature with the meter's own function key; the app follows it."
            return
        }
        _history.value = emptyList()
        operation(fn.configure)
    }

    private val _thermocouple = MutableStateFlow<String?>(null)

    /** Thermocouple type for temperature readings (B, E, J, K, N, R, S or T). */
    val thermocouple: StateFlow<String?> = _thermocouple

    fun readThermocouple() {
        scope.launch { _thermocouple.value = session.query("SYST:DMM:TEMP:TYPE?")?.trim()?.trim('"')?.uppercase()?.takeIf { it.length == 1 } }
    }

    fun setThermocouple(type: String) {
        _thermocouple.value = type
        scope.launch {
            val errs = session.commandResult("SYST:DMM:TEMP:TYPE $type")
            _error.value = errs.firstOrNull()?.let { "Thermocouple: $it" }
        }
    }

    fun autoRange() = operation("DMM:AUTO")

    fun range(index: Int) = operation("DMM:RANG $index")

    private companion object {
        const val NO_READING = "No reading"
    }

    /** A function or range change holds the link until the meter settled (up to 8 s). */
    private fun operation(cmd: String) {
        scope.launch {
            val errs = session.operation(cmd)
            _error.value = errs.firstOrNull()?.let { "$cmd: $it" }
        }
    }
}
