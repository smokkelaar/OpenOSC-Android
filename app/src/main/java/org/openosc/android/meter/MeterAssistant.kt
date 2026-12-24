package org.openosc.android.meter

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.openosc.core.dmm.Conversion
import org.openosc.core.dmm.DischargeState
import org.openosc.core.dmm.DischargeTest
import org.openosc.core.dmm.EventState
import org.openosc.core.dmm.EventTimer
import org.openosc.core.dmm.LoggedReading
import org.openosc.core.dmm.LongTrend
import org.openosc.core.dmm.MeterControl
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dmm.MeterReading
import org.openosc.core.dmm.RunningStats
import org.openosc.core.dmm.SortResult
import org.openosc.core.dmm.Speech
import org.openosc.core.dmm.StableDetector
import org.openosc.core.dmm.StatsSnapshot
import org.openosc.core.dmm.ToleranceCheck
import org.openosc.core.dmm.TrendColumn
import org.openosc.core.dmm.celsiusToFahrenheit
import org.openosc.core.scope.Units
import java.util.Locale
import kotlin.math.abs

enum class SpeakMode(val label: String) { OFF("Off"), CHANGE("On change"), EVERY_5S("Every 5 s"), EVERY_15S("Every 15 s") }

data class AssistantOptions(
    val speak: SpeakMode = SpeakMode.OFF,
    val autoCapture: Boolean = false,
    val continuityAlert: Boolean = true,
    val continuityOhms: Double = 30.0,
    val vibrate: Boolean = true,
    val logging: Boolean = false,
    /** Parts sorting: each settled reading is judged against this, or null when off. */
    val sort: ToleranceCheck? = null,
    /** Diode test: a tone on a short, a pip on a good junction. */
    val diodeSound: Boolean = true,
    /** The reading in another unit (an RTD in °C, a current loop in bar, a level in dBu). */
    val conversion: Conversion = Conversion(),
    val fahrenheit: Boolean = false,
    /** Sound the alarm each time an event begins. */
    val eventAlarm: Boolean = true,
)

/** Tally of the parts sorted so far, and the last verdict. */
data class SortTally(val pass: Int = 0, val low: Int = 0, val high: Int = 0, val last: SortResult? = null, val lastValue: Double? = null, val lastDeviation: Double? = null, val values: List<Double> = emptyList())

/** What the meter screen shows: the live reading after REL and HOLD, plus statistics. */
data class MeterView(
    /** The meter's own reading. */
    val reading: MeterReading? = null,
    /** The reading after the conversion, before REL and HOLD; null on overload. */
    val value: Double? = null,
    val unit: String = "",
    /** What the conversion has to say: LOOP OPEN, FAULT LOW, OUT OF RANGE. */
    val tag: String? = null,
    /** The conversion at work, or null when the reading is as measured. */
    val conversion: String? = null,
    val display: Double? = null,
    val relative: Double? = null,
    val hold: Boolean = false,
    val stats: StatsSnapshot? = null,
    val trend: List<Pair<Long, Double>> = emptyList(),
    /** The trend since the statistics were reset, however long that is. */
    val history: List<TrendColumn> = emptyList(),
) {
    /** The big digits as text. */
    fun text(digits: Int = 5): String = when {
        reading == null -> "--"
        reading.overload && !hold -> "OL"
        else -> Units.reading(display, unit, digits)
    }
}

/**
 * The phone's additions to the multimeter: spoken readings for hands-free probing,
 * AutoHold-style capture of each settled test point, a continuity beep and vibration,
 * min/max/mean statistics and a time-stamped log with the phone's clock.
 */
class MeterAssistant(private val context: Context, private val scope: CoroutineScope) {
    private val _view = MutableStateFlow(MeterView())
    val view: StateFlow<MeterView> = _view
    val options = MutableStateFlow(AssistantOptions())
    private val _log = MutableStateFlow<List<LoggedReading>>(emptyList())
    val log: StateFlow<List<LoggedReading>> = _log
    private val _captures = MutableStateFlow<List<LoggedReading>>(emptyList())
    val captures: StateFlow<List<LoggedReading>> = _captures
    private val _tally = MutableStateFlow(SortTally())
    val tally: StateFlow<SortTally> = _tally
    private var discharge: DischargeTest? = null
    private val _discharge = MutableStateFlow<DischargeState?>(null)
    /** The running (or finished) battery test, or null. */
    val dischargeState: StateFlow<DischargeState?> = _discharge

    private var eventTimer: EventTimer? = null
    private val _events = MutableStateFlow<EventState?>(null)
    /** The running (or stopped) event counter, or null. */
    val events: StateFlow<EventState?> = _events

    private val stats = RunningStats()
    private val longTrend = LongTrend()
    private val diodeStable = StableDetector(window = 3, relTol = 0.01)
    private val stable = StableDetector()
    private var lastFunction: MeterFunction? = null
    private var lastConversion: Pair<Conversion, Boolean>? = null
    private var lastSpokenAt = 0L
    private var lastSpokenValue: Double? = null
    private var lastAlertAt = 0L
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var tone: ToneGenerator? = null
    private var job: Job? = null

    fun attach(meter: MeterControl) {
        job?.cancel()
        job = scope.launch { meter.reading.collect { r -> if (r != null) onReading(r) } }
    }

    fun detach() {
        job?.cancel()
        job = null
    }

    fun toggleHold() {
        _view.value = _view.value.copy(hold = !_view.value.hold)
    }

    fun toggleRelative() {
        val v = _view.value
        _view.value = if (v.relative != null) v.copy(relative = null) else v.copy(relative = v.value)
    }

    fun resetStats() {
        stats.reset()
        longTrend.reset()
        _view.value = _view.value.copy(stats = null, trend = emptyList(), history = emptyList())
    }

    fun clearLog() {
        _log.value = emptyList()
    }

    fun clearCaptures() {
        _captures.value = emptyList()
        stable.reset()
    }

    /** Captures the current reading as a test point now (remote button), with a beep. */
    fun captureNow() {
        val r = _view.value.reading ?: return
        val v = if (r.overload) null else _view.value.display
        _captures.value = _captures.value + LoggedReading(r.atMs, r.function, v, "manual ${_captures.value.size + 1}", loggedUnit(r))
        beep(ToneGenerator.TONE_PROP_ACK, 120)
        buzz(40)
        if (options.value.speak != SpeakMode.OFF || options.value.autoCapture) speak(spoken(r, v), flush = true)
    }

    fun resetTally() {
        _tally.value = SortTally()
        stable.reset()
    }

    /** Starts a battery test; see [DischargeTest]. */
    fun startDischarge(loadOhms: Double?, cutoffVolts: Double?, nominalVolts: Double?) {
        discharge = DischargeTest(loadOhms, cutoffVolts, nominalVolts)
        _discharge.value = DischargeState()
    }

    fun stopDischarge() {
        discharge = null
    }

    fun clearDischarge() {
        discharge = null
        _discharge.value = null
    }

    /** Counts and times how often the reading is above (or below) [limit]; see [EventTimer]. */
    fun startEvents(limit: Double, above: Boolean) {
        eventTimer = EventTimer(limit, above)
        _events.value = EventState()
    }

    fun stopEvents() {
        eventTimer = null
    }

    fun clearEvents() {
        eventTimer = null
        _events.value = null
    }

    val eventsRunning: Boolean get() = eventTimer != null

    val dischargeRunning: Boolean get() = discharge != null && _discharge.value?.done != true

    fun update(change: (AssistantOptions) -> AssistantOptions) {
        val old = options.value
        val o = change(old)
        options.value = o
        if (o.speak != SpeakMode.OFF || o.autoCapture || o.sort != null) ensureTts()
        if (o.sort != old.sort) resetTally()
        if (o.logging && !old.logging) _log.value = emptyList()
    }

    /** The unit for the log when it is not the function's own. */
    private fun loggedUnit(r: MeterReading): String? = _view.value.unit.takeIf { it != r.function?.unit }

    private fun spoken(r: MeterReading, value: Double?): String {
        val v = _view.value
        return when {
            r.overload -> "overload"
            value == null -> v.tag?.lowercase() ?: "no reading"
            v.unit != r.function?.unit -> Speech.number(value, v.unit)
            else -> Speech.say(r.function, value, false)
        }
    }

    private fun onReading(r: MeterReading) {
        val o = options.value
        val conversionKey = o.conversion to o.fahrenheit
        if (r.function != lastFunction || conversionKey != lastConversion) {
            lastFunction = r.function
            lastConversion = conversionKey
            stats.reset()
            longTrend.reset()
            stable.reset()
            diodeStable.reset()
            _view.value = _view.value.copy(relative = null, stats = null, trend = emptyList(), history = emptyList())
        }
        val raw = r.value
        var v = raw
        var unit = r.function?.unit ?: ""
        var tag: String? = null
        var conversion: String? = null
        val fn = r.function
        if (fn != null && o.conversion.appliesTo(fn)) {
            // The unit shows while the input is open too.
            val c = o.conversion.convert(fn, raw ?: 0.0)
            unit = c.unit
            conversion = o.conversion.summary
            if (raw != null) {
                v = c.value
                tag = c.tag
            }
        }
        if (o.fahrenheit && unit == "°C") {
            unit = "°F"
            v = v?.let { celsiusToFahrenheit(it) }
        }
        if (v != null) {
            stats.add(v, r.atMs)
            longTrend.add(r.atMs, v)
        }
        val cur = _view.value
        val rel = cur.relative
        val shown = if (cur.hold) cur.display else v?.let { if (rel != null) it - rel else it }
        val trend = if (v != null) (cur.trend + (r.atMs to v)).takeLast(600) else cur.trend
        _view.value = cur.copy(
            reading = r, value = v, unit = unit, tag = tag, conversion = conversion, display = shown,
            stats = if (stats.count > 0) stats.snapshot() else null, trend = trend, history = longTrend.snapshot(),
        )

        if (o.logging) _log.value = (_log.value + LoggedReading(r.atMs, r.function, v, tag ?: "", loggedUnit(r))).takeLast(100_000)

        eventTimer?.let { t ->
            // A conversion without a value (an open loop) is no reading, so no event either.
            if (r.overload || v != null) {
                val before = _events.value?.count ?: 0
                val st = t.add(r.atMs, if (r.overload) null else v)
                _events.value = st
                if (st.count > before && o.eventAlarm) alert()
            }
        }

        discharge?.let { d ->
            val before = _discharge.value?.done == true
            val st = d.add(r.atMs, r.function, if (r.overload) null else raw)
            _discharge.value = st
            if (st.done && !before) {
                alert()
                speak("Battery test finished, ${st.mAh.toInt()} milliamp hours", flush = true)
                discharge = null
            }
        }

        val sort = o.sort
        if (sort != null) {
            stable.offer(if (r.overload) null else v)?.let { s ->
                val verdict = sort.judge(s)
                val t = _tally.value
                _tally.value = when (verdict) {
                    SortResult.PASS -> t.copy(pass = t.pass + 1)
                    SortResult.LOW -> t.copy(low = t.low + 1)
                    SortResult.HIGH -> t.copy(high = t.high + 1)
                }.copy(last = verdict, lastValue = s, lastDeviation = sort.deviationPct(s), values = (t.values + s).takeLast(2000))
                _captures.value = _captures.value + LoggedReading(r.atMs, r.function, s, verdict.label, loggedUnit(r))
                if (verdict == SortResult.PASS) {
                    beep(ToneGenerator.TONE_PROP_ACK, 120)
                    buzz(40)
                } else {
                    beep(ToneGenerator.TONE_PROP_NACK, 300)
                    buzz(200)
                }
                speak(if (verdict == SortResult.PASS) "good" else verdict.label.lowercase(), flush = true)
            }
        } else if (o.autoCapture) {
            stable.offer(if (r.overload) null else v)?.let { s ->
                _captures.value = _captures.value + LoggedReading(r.atMs, r.function, s, "capture ${_captures.value.size + 1}", loggedUnit(r))
                beep(ToneGenerator.TONE_PROP_ACK, 120)
                buzz(40)
                speak(spoken(r, s), flush = true)
            }
        }

        if (o.speak != SpeakMode.OFF && !o.autoCapture && o.sort == null) {
            val now = System.currentTimeMillis()
            val due = when (o.speak) {
                SpeakMode.CHANGE -> {
                    val last = lastSpokenValue
                    now - lastSpokenAt > 2500 && (last == null || v == null || abs(v - last) > abs(last) * 0.01 + 1e-9)
                }
                SpeakMode.EVERY_5S -> now - lastSpokenAt > 5000
                SpeakMode.EVERY_15S -> now - lastSpokenAt > 15000
                SpeakMode.OFF -> false
            }
            if (due) {
                lastSpokenAt = now
                lastSpokenValue = v
                speak(spoken(r, shown), flush = false)
            }
        }

        if (o.diodeSound && fn == MeterFunction.DIODE) {
            // A short sounds on and on; a junction (or an LED) gives one pip when it settles.
            if (raw != null && raw < DIODE_SHORT_VOLTS) {
                diodeStable.reset()
                val now = System.currentTimeMillis()
                if (now - lastAlertAt > 300) {
                    lastAlertAt = now
                    beep(ToneGenerator.TONE_CDMA_PIP, 280)
                }
            } else if (diodeStable.offer(if (r.overload) null else raw) != null) {
                beep(ToneGenerator.TONE_PROP_ACK, 120)
                buzz(40)
            }
        }

        if (o.continuityAlert && r.function == MeterFunction.CONT && raw != null && raw <= o.continuityOhms) {
            val now = System.currentTimeMillis()
            if (now - lastAlertAt > 300) {
                lastAlertAt = now
                beep(ToneGenerator.TONE_CDMA_PIP, 250)
                if (o.vibrate) buzz(60)
            }
        }
    }

    /** Speaks [text] now, for guided procedures. */
    fun say(text: String) = speak(text, flush = true)

    /** A pass (short ack and tick) or fail (long nack and buzz) cue; null for a neutral pip. */
    fun cue(pass: Boolean?) {
        when (pass) {
            true -> {
                beep(ToneGenerator.TONE_PROP_ACK, 120)
                buzz(40)
            }
            false -> {
                beep(ToneGenerator.TONE_PROP_NACK, 300)
                buzz(200)
            }
            null -> beep(ToneGenerator.TONE_CDMA_PIP, 120)
        }
    }

    /** A short alarm (beep and vibration), for the scope's mask test. */
    fun alert() {
        beep(ToneGenerator.TONE_PROP_NACK, 300)
        buzz(120)
    }

    private fun ensureTts() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) tts?.language = Locale.getDefault()
        }
    }

    private fun speak(text: String, flush: Boolean) {
        ensureTts()
        if (!ttsReady) return
        tts?.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "openosc-dmm")
    }

    private fun beep(type: Int, ms: Int) {
        try {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80).also { tone = it }
            t.startTone(type, ms)
        } catch (_: RuntimeException) {
            // No tone generator on this device.
        }
    }

    private fun buzz(ms: Long) {
        if (!options.value.vibrate) return
        val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        try {
            vib?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: SecurityException) {
        }
    }

    fun release() {
        detach()
        tts?.shutdown()
        tts = null
        tone?.release()
        tone = null
    }

    private companion object {
        const val DIODE_SHORT_VOLTS = 0.05
    }
}
