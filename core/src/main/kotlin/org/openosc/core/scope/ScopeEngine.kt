package org.openosc.core.scope

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.openosc.core.model.DeviceInfo
import org.openosc.core.model.FirmwareMeasurements
import org.openosc.core.model.Frame
import org.openosc.core.model.FrameKind
import org.openosc.core.model.Preamble
import org.openosc.core.model.ScopeSettings
import org.openosc.core.model.ScopeStatus
import org.openosc.core.model.Sweep
import org.openosc.core.model.Trace
import org.openosc.core.proto.Parsers
import org.openosc.core.scpi.ScpiSession
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the engine is doing. */
sealed class EngineState {
    data object Idle : EngineState()
    data object Starting : EngineState()
    data object Running : EngineState()
    data class Failed(val message: String) : EngineState()
}

data class EngineStats(
    val framesPerSecond: Double = 0.0,
    val bytesPerSecond: Double = 0.0,
    val lastFrameMs: Long = 0,
    val skipped: Long = 0,
)

/** The raw record the screen window is cut from (WAV:PRE? with WAV:POIN 0). */
data class RecordInfo(val count: Int, val sampleInterval: Double, val start: Double)

/** The WAV:STAR/STOP/POIN window currently in force (1-based, inclusive). */
data class FetchWindow(val start: Int, val count: Int, val points: Int)

/**
 * The acquisition loop and the scope controls, independent of any UI.
 *
 * Per frame: `WAV:SNAP` + `WAV:FRAM?` in one write (both channels of one acquisition in a
 * single block), then the frame is published. The screen window is cut from the raw record
 * with a margin on each side so the phone can reconstruct sin(x)/x and pan a little without
 * a new fetch. When the acquisition stops, the whole record is fetched once and the phone
 * zooms and pans in it locally. Settings are re-read with one `ACQ:SETT?`, status with one
 * `ACQ:STAT?`, so knob turns on the meter show up within a second.
 */
class ScopeEngine(private val session: ScpiSession, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    private val _info = MutableStateFlow<DeviceInfo?>(null)
    private val _settings = MutableStateFlow<ScopeSettings?>(null)
    private val _status = MutableStateFlow<ScopeStatus?>(null)
    private val _frame = MutableStateFlow<Frame?>(null)
    private val _record = MutableStateFlow<Frame?>(null)
    private val _overview = MutableStateFlow<Frame?>(null)
    private val _firmwareMeas = MutableStateFlow<Map<Int, FirmwareMeasurements>>(emptyMap())
    private val _stats = MutableStateFlow(EngineStats())
    private val _recordInfo = MutableStateFlow<RecordInfo?>(null)
    private val _window = MutableStateFlow<FetchWindow?>(null)
    private val _swapped = MutableStateFlow(false)
    private val _autoSetupRunning = MutableStateFlow(false)

    val state: StateFlow<EngineState> = _state
    val info: StateFlow<DeviceInfo?> = _info
    val settings: StateFlow<ScopeSettings?> = _settings
    val status: StateFlow<ScopeStatus?> = _status

    /** Latest screen frame while running. */
    val frame: StateFlow<Frame?> = _frame

    /** The whole record, fetched once after the acquisition stops. */
    val record: StateFlow<Frame?> = _record

    /** Min/max envelope of the whole record, refreshed about once a second. */
    val overview: StateFlow<Frame?> = _overview
    val firmwareMeasurements: StateFlow<Map<Int, FirmwareMeasurements>> = _firmwareMeas
    val stats: StateFlow<EngineStats> = _stats
    val recordInfo: StateFlow<RecordInfo?> = _recordInfo
    val window: StateFlow<FetchWindow?> = _window

    /**
     * The meter's "Swap CH1/CH2" display setting. The meter's screen then calls input 2 CH1, but
     * remote commands and replies keep the inputs' own numbers. The engine translates, so a
     * channel has the same name in the app as on the meter.
     */
    val swapped: StateFlow<Boolean> = _swapped

    /** Auto Setup is at work on the meter: no frames until it ends. */
    val autoSetupRunning: StateFlow<Boolean> = _autoSetupRunning

    /** Maximum points per channel for the running screen fetch. */
    @Volatile
    var pointsCap: Int = 4096
        set(value) {
            field = value.coerceIn(256, 65536)
            windowDirty = true
        }

    /**
     * Fetch at least a quarter of the screen extra on both sides, so that a filter on the phone
     * settles before the part that shows. Long records then have fewer points on the screen.
     */
    @Volatile
    var wideMargin = false
        set(value) {
            if (field != value) windowDirty = true
            field = value
        }

    private val _hdAvailable = MutableStateFlow(false)

    /** The meter can send the mean of all samples behind each point (firmware 0.24 and later). */
    val hdAvailable: StateFlow<Boolean> = _hdAvailable

    /** Ask for those means: less noise and finer steps than the 8-bit samples, at twice the data. */
    @Volatile
    var hd = false
        set(value) {
            field = value
            windowDirty = true
        }

    /** What the meter was last told. */
    @Volatile
    private var hdApplied = false

    /** Ask the instrument for its own measurements (WAV:MEAS?) a few times per second. */
    @Volatile
    var firmwareMeasurementsEnabled = false

    /** Fetch the WAV:ENV? overview of the whole record while running. */
    @Volatile
    var overviewEnabled = true

    /** Points of all channels together fetched when stopped (the whole record when it fits). */
    @Volatile
    var deepFetchBudget: Int = 262_144

    /** Rough link throughput, used to give large transfers enough time (Bluetooth is slow). */
    @Volatile
    var linkBytesPerSecond: Double = 1_000_000.0

    /** Minimum time between frames (ms); 16 ms caps the rate near 60 frames per second. */
    @Volatile
    var minFrameIntervalMs: Long = 16

    /** Pan while running: shift of the fetched window from the instrument's screen, seconds. */
    @Volatile
    var viewShift: Double = 0.0
        set(value) {
            field = value
            windowDirty = true
        }

    @Volatile private var windowDirty = true
    @Volatile private var settingsDirty = true
    @Volatile private var recordDirty = false
    private var loopJob: Job? = null
    private var controlJob: Job? = null
    private val controls = Channel<Control>(Channel.UNLIMITED)

    private var lastSettingsMs = 0L
    private var lastStatusMs = 0L
    private var lastOverviewMs = 0L

    /** The record changed since the last overview (time base, depth, channels). */
    private var overviewStale = true
    private var lastMeasMs = 0L
    private var lastSeq = -1L
    private var deepFetchedSeq = -1L // ACQ:FRAM? when the stopped record was fetched (-1: not known).
    private var lastSeqCheckMs = 0L
    private var lastSwapMs = 0L
    private var swapSupported = true

    /** The sweep SINGLE replaced: the meter stays in Single for good, so RUN puts this one back. */
    private var sweepBeforeSingle: Sweep? = null
    private var deepFetched = false
    private var nanStreak = 0
    private var rolling = false

    fun start() {
        if (loopJob?.isActive == true) return
        controlJob = scope.launch { controlLoop() }
        loopJob = scope.launch {
            try {
                _state.value = EngineState.Starting
                connect()
                _state.value = EngineState.Running
                acquisitionLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                session.note("! engine stopped: ${e.message}")
                _state.value = EngineState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        controlJob?.cancel()
        loopJob = null
        controlJob = null
        _state.value = EngineState.Idle
    }

    // ------------------------------------------------------------------ controls

    private sealed class Control {
        class Cmd(val text: String, val affectsWindow: Boolean = true) : Control()
        /** A command the meter works on for a while (Auto Setup): the link waits for its end. */
        class Operation(val text: String) : Control()
        class Query(val text: String, val result: (String?) -> Unit) : Control()
    }

    /** Commands queued but not yet sent; a settings read while any are pending is stale. */
    private val commandsPending = java.util.concurrent.atomic.AtomicInteger(0)

    /** Commands sent so far: a settings read that a command overtook is stale too. */
    @Volatile private var commandsSent = 0L

    private fun send(cmd: String, affectsWindow: Boolean = true) {
        commandsPending.incrementAndGet()
        if (!controls.trySend(Control.Cmd(cmd, affectsWindow)).isSuccess) commandsPending.decrementAndGet()
    }

    /** Any SCPI command; settings are re-read afterwards. */
    fun command(cmd: String) = send(cmd)

    /** Any SCPI query, answered through [result] (null on timeout). */
    fun query(cmd: String, result: (String?) -> Unit) {
        controls.trySend(Control.Query(cmd, result))
    }

    fun run() {
        val sweep = sweepBeforeSingle
        sweepBeforeSingle = null
        if (sweep != null && _status.value?.sweep == Sweep.SINGLE) {
            _status.value = _status.value?.copy(sweep = sweep)
            send("TRIG:SWE ${sweep.scpi}", affectsWindow = false)
        }
        send("RUN")
        _status.value = _status.value?.copy(triggerState = "RUN")
        deepFetched = false
    }

    fun stopAcquisition() = send("STOP")

    fun single() {
        val sweep = _status.value?.sweep
        if (sweep != null && sweep != Sweep.SINGLE) {
            sweepBeforeSingle = sweep
            _status.value = _status.value?.copy(sweep = Sweep.SINGLE)
        }
        send("SING")
        deepFetched = false
    }

    /**
     * Auto Setup tries several settings and needs every record free each time: a frame read
     * meanwhile makes the meter give up ("cannot apply acquisition"). So the record is released
     * and the link is held until the meter is done.
     */
    fun autoSetup() {
        _autoSetupRunning.value = true
        commandsPending.incrementAndGet()
        if (!controls.trySend(Control.Operation("AUT")).isSuccess) {
            commandsPending.decrementAndGet()
            _autoSetupRunning.value = false
        }
    }

    /** Forces a trigger while armed; a stopped (held) record has nothing to force, as on the meter. */
    fun forceTrigger() {
        if (_status.value?.stopped == true) return
        send("TFOR", affectsWindow = false)
    }

    fun setTimeScale(seconds: Double) {
        val v = Ladders.nearest(seconds).coerceIn(Ladders.TIME_MIN, Ladders.TIME_MAX)
        optimistic { it.copy(timeScale = v) }
        viewShift = 0.0
        send("TIM:SCAL ${Units.scpi(v)}")
    }

    fun stepTimeScale(dir: Int) {
        val cur = _settings.value?.timeScale ?: return
        setTimeScale(Ladders.step(cur, dir, Ladders.TIME_MIN, Ladders.TIME_MAX))
    }

    /** Trigger position across the screen, percent (0 = left edge). */
    fun setTriggerPosition(percent: Double) {
        val p = percent.coerceIn(0.0, 100.0)
        optimistic { it.copy(triggerPosition = p, timeOffset = (0.5 - p / 100.0) * 10.0 * it.timeScale) }
        send("TRIG:POS ${Units.scpi((p * 10).roundToInt() / 10.0)}")
    }

    fun setChannelEnabled(ch: Int, on: Boolean) {
        optimisticChannel(ch) { it.copy(enabled = on) }
        send("CHAN$ch:DISP ${if (on) "ON" else "OFF"}")
    }

    /** Sets the V/div to the meter's range nearest [voltsPerDiv] (its table times the probe). */
    fun setChannelScale(ch: Int, voltsPerDiv: Double) {
        val v = Ladders.nearestVolts(voltsPerDiv, probeOf(ch))
        optimisticChannel(ch) { it.copy(scale = v) }
        send("CHAN$ch:SCAL ${Units.scpi(v)}", affectsWindow = false)
    }

    fun stepChannelScale(ch: Int, dir: Int) {
        val cur = _settings.value?.channel(ch)?.scale ?: return
        setChannelScale(ch, Ladders.stepVolts(cur, dir, probeOf(ch)))
    }

    private fun probeOf(ch: Int): Double = _settings.value?.channel(ch)?.probe?.takeIf { it > 0 } ?: 1.0

    fun setChannelOffset(ch: Int, volts: Double) {
        val scale = _settings.value?.channel(ch)?.scale ?: 1.0
        val v = volts.coerceIn(-4 * scale, 4 * scale)
        optimisticChannel(ch) { it.copy(offset = v) }
        send("CHAN$ch:OFFS ${Units.scpi(v)}", affectsWindow = false)
    }

    fun setCoupling(ch: Int, ac: Boolean) {
        optimisticChannel(ch) { it.copy(acCoupled = ac) }
        send("CHAN$ch:COUP ${if (ac) "AC" else "DC"}", affectsWindow = false)
    }

    fun setProbe(ch: Int, factor: Double) {
        optimisticChannel(ch) { it.copy(probe = factor) }
        send("CHAN$ch:PROB ${Units.scpi(factor)}", affectsWindow = false)
    }

    fun setTriggerSource(ch: Int) {
        optimistic { it.copy(triggerSource = ch) }
        send("TRIG:EDGE:SOUR CHAN$ch", affectsWindow = false)
    }

    fun setTriggerSlope(rising: Boolean) {
        optimistic { it.copy(triggerRising = rising) }
        send("TRIG:EDGE:SLOP ${if (rising) "POS" else "NEG"}", affectsWindow = false)
    }

    fun setTriggerLevel(volts: Double) {
        optimistic { it.copy(triggerLevel = volts) }
        send("TRIG:EDGE:LEV ${Units.scpi(volts)}", affectsWindow = false)
    }

    fun setNoiseReject(on: Boolean) {
        optimistic { it.copy(noiseReject = on) }
        send("TRIG:EDGE:NREJ ${if (on) 1 else 0}", affectsWindow = false)
    }

    /** Trigger type: EDGE, PULS (pulse width), RUNT, SLOP (rise/fall time) or VID (video). */
    fun setTriggerMode(mode: String) {
        optimistic { it.copy(triggerMode = mode) }
        send("TRIG:MODE $mode", affectsWindow = false)
    }

    /** Time condition of pulse width, runt and rise/fall: ANY, LESS, GRE, INS or OUTS. */
    fun setTriggerWhen(condition: String) {
        optimistic { it.copy(triggerWhen = condition) }
        send("TRIG:WHEN $condition", affectsWindow = false)
    }

    fun setTriggerTimeLow(seconds: Double) {
        optimistic { it.copy(triggerTimeLow = seconds) }
        send("TRIG:TIME:LOW ${Units.scpi(seconds)}", affectsWindow = false)
    }

    fun setTriggerTimeHigh(seconds: Double) {
        optimistic { it.copy(triggerTimeHigh = seconds) }
        send("TRIG:TIME:UPP ${Units.scpi(seconds)}", affectsWindow = false)
    }

    fun setTriggerLevelLow(volts: Double) {
        optimistic { it.copy(triggerLevelLow = volts) }
        send("TRIG:LEV:LOW ${Units.scpi(volts)}", affectsWindow = false)
    }

    fun setTriggerLevelHigh(volts: Double) {
        optimistic { it.copy(triggerLevelHigh = volts) }
        send("TRIG:LEV:HIGH ${Units.scpi(volts)}", affectsWindow = false)
    }

    /** Pulse polarity for the qualified types (the edge slope for Edge). */
    fun setTriggerPolarity(positive: Boolean) {
        optimistic { it.copy(triggerRising = positive) }
        send("TRIG:POL ${if (positive) "POS" else "NEG"}", affectsWindow = false)
    }

    fun setSweep(sweep: Sweep) {
        sweepBeforeSingle = null
        _status.value = _status.value?.copy(sweep = sweep)
        send("TRIG:SWE ${sweep.scpi}", affectsWindow = false)
    }

    fun setRoll(allowed: Boolean) {
        optimistic { it.copy(rollAllowed = allowed) }
        send("ACQ:ROLL ${if (allowed) 1 else 0}")
    }

    fun setMemoryDepth(points: Int) = send("ACQ:MDEP $points")

    private fun optimistic(change: (ScopeSettings) -> ScopeSettings) {
        val cur = _settings.value ?: return
        _settings.value = change(cur)
    }

    private fun optimisticChannel(ch: Int, change: (org.openosc.core.model.ChannelSettings) -> org.openosc.core.model.ChannelSettings) {
        optimistic { s ->
            s.copy(channels = s.channels.mapIndexed { i, c -> if (i == ch - 1) change(c) else c })
        }
    }

    private suspend fun controlLoop() {
        val pending = ArrayDeque<Control>()
        while (true) {
            if (pending.isEmpty()) pending.addLast(controls.receive())
            // Drain whatever queued up meanwhile; a burst of the same setting (a drag) collapses
            // to its newest value.
            while (true) pending.addLast(controls.tryReceive().getOrNull() ?: break)
            val c = pending.removeFirst()
            if (c is Control.Cmd) {
                val next = pending.firstOrNull()
                if (next is Control.Cmd && header(next.text) == header(c.text)) {
                    commandsPending.decrementAndGet()
                    continue
                }
            }
            try {
                when (c) {
                    is Control.Cmd -> {
                        try {
                            session.command(physical(c.text), checkError = true)
                        } finally {
                            commandsSent++
                            commandsPending.decrementAndGet()
                        }
                        settingsDirty = true
                        if (c.affectsWindow) {
                            recordDirty = true
                            windowDirty = true
                        }
                    }
                    is Control.Operation -> {
                        try {
                            // WAV:SNAP lets go of the record the last frame was read from.
                            session.operation(c.text, AUTO_SETUP_TIMEOUT_MS, before = listOf("WAV:SNAP"))
                                .forEach { session.note("! ${c.text}: $it") }
                        } finally {
                            _autoSetupRunning.value = false
                            commandsSent++
                            commandsPending.decrementAndGet()
                        }
                        settingsDirty = true
                        recordDirty = true
                        windowDirty = true
                    }
                    is Control.Query -> c.result(session.query(physical(c.text)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                session.note("! control '${(c as? Control.Cmd)?.text}' failed: ${e.message}")
            }
        }
    }

    private fun header(cmd: String): String = cmd.substringBefore(' ').uppercase()

    // ------------------------------------------------------------------ Swap CH1/CH2

    /** [cmd] with the app's channel numbers turned into the meter's inputs. */
    private fun physical(cmd: String): String = if (_swapped.value) swapChannelNames(cmd) else cmd

    private fun logical(s: ScopeSettings): ScopeSettings =
        if (!_swapped.value) s else s.copy(triggerSource = 3 - s.triggerSource, channels = s.channels.reversed())

    private fun logical(st: ScopeStatus): ScopeStatus =
        if (!_swapped.value) st else st.copy(counterHz = st.counterHz.reversed())

    private fun logical(f: Frame): Frame =
        if (!_swapped.value) f else Frame(f.seq, f.traces.map { Trace(3 - it.channel, it.pre, it.min, it.max, it.mean) }.sortedBy { it.channel }, f.kind, f.receivedAtMs)

    private suspend fun readSwap() {
        lastSwapMs = now()
        if (!swapSupported) return
        val line = session.query("SYST:SET? \"display.swap_channels\"")?.trim()?.trim('"')
        val on = Parsers.bool(line) ?: line?.lowercase()?.toBooleanStrictOrNull()
        if (on == null) {
            // OpenOSC 0.23.2 and older do not report it.
            if (line == "NAN") swapSupported = false
            return
        }
        if (on == _swapped.value) return
        _swapped.value = on
        session.note(if (on) ". the meter shows CH1 and CH2 swapped: following it" else ". CH1 and CH2 as wired")
        settingsDirty = true
        windowDirty = true
        recordDirty = true
        deepFetched = false
        _overview.value = null
        overviewStale = true
    }

    /** True for a frame the meter had to break off: it pads the rest with zeros and queues -230. */
    private suspend fun interrupted(data: ByteArray): Boolean {
        if (!endsInPadding(data)) return false
        // A signal below the screen reads as zeros too: only the error tells them apart.
        return session.readErrors().any { it.startsWith("-230") }
    }

    // ------------------------------------------------------------------ acquisition

    private suspend fun connect() {
        val idn = session.query("*IDN?") ?: throw IllegalStateException("no answer to *IDN?")
        val cap = session.query("SYST:CAP?")
        val info = Parsers.parseDeviceInfo(idn, cap)
        _info.value = info
        session.note(". connected: $idn")
        session.command("*CLS")
        readSwap()
        readSettings()
        readStatus()
        val peak = session.query("WAV:POIN:MODE?")?.let { it != "NAN" } ?: false
        val setup = mutableListOf("WAV:MODE RAW", "WAV:FORM BYTE")
        if (peak) {
            // Firmware 0.24 and later also sends the mean of each bucket.
            session.command("WAV:POIN:MODE MEAN")
            _hdAvailable.value = session.query("WAV:POIN:MODE?")?.trim()?.uppercase() == "MEAN"
            session.command("*CLS")
            hdApplied = hd && _hdAvailable.value
            setup += "WAV:POIN:MODE ${if (hdApplied) "MEAN" else "PEAK"}"
        }
        session.commands(setup)
        windowDirty = true
        recordDirty = true
    }

    private suspend fun readSettings() {
        val sentBefore = commandsSent
        var line = session.query("ACQ:SETT?")
        if (line == null || line == "NAN") {
            // Firmware without the grouped query: ask the fields one by one.
            val parts = Parsers.SETTINGS_FIELDS.map { session.query(it) ?: "NAN" }
            line = parts.joinToString("|")
        }
        val s = logical(Parsers.parseSettings(line) ?: return)
        // Read before a command the user gave (or while one waits): it would undo the optimistic
        // value until the next read. Read again after it, unless commands keep coming for 2 s.
        if ((commandsPending.get() > 0 || commandsSent != sentBefore) && _settings.value != null && now() - lastSettingsMs < 2000) {
            settingsDirty = true
            return
        }
        val old = _settings.value
        _settings.value = s
        lastSettingsMs = now()
        settingsDirty = false
        if (old == null || old.timeScale != s.timeScale || old.triggerPosition != s.triggerPosition ||
            old.memoryDepth != s.memoryDepth || old.channel(1).enabled != s.channel(1).enabled ||
            old.channel(2).enabled != s.channel(2).enabled
        ) {
            recordDirty = true
            windowDirty = true
            overviewStale = true
        }
    }

    private suspend fun readStatus() {
        var line = session.query("ACQ:STAT?")
        if (line == null || line == "NAN") {
            line = Parsers.STATUS_FIELDS.map { session.query(it) ?: "NAN" }.joinToString("|")
        }
        val st = logical(Parsers.parseStatus(line) ?: return)
        val wasStopped = _status.value?.stopped ?: false
        _status.value = st
        lastStatusMs = now()
        if (wasStopped && !st.stopped) {
            deepFetched = false
            windowDirty = true
        }
    }

    private suspend fun readRecord(): RecordInfo? {
        session.command("WAV:POIN 0")
        val pre = session.query("WAV:PRE?")?.let { Preamble.parse(it) } ?: return null
        val info = RecordInfo(pre.points, pre.xinc, recordStart(pre))
        _recordInfo.value = info
        recordDirty = false
        return info
    }

    /** Some builds answer xorig 0 in Auto without a trigger event; derive the start from POS. */
    private fun recordStart(pre: Preamble): Double {
        val pos = _settings.value?.triggerPosition ?: 50.0
        if (pos <= 0.0 || kotlin.math.abs(pre.xorig) > 0.5 * pre.xinc) return pre.xorig
        return -(pos / 100.0) * pre.points * pre.xinc
    }

    /** Screen window plus margins in raw samples, as in the desktop app. */
    internal fun computeWindow(rec: RecordInfo, s: ScopeSettings, cap: Int, shift: Double): FetchWindow {
        val recN = max(1, rec.count)
        val posFrac = (s.triggerPosition / 100.0).coerceIn(0.0, 1.0)
        val screenN = if (rec.sampleInterval > 0) 10.0 * s.timeScale / rec.sampleInterval else recN.toDouble()
        val n = screenN.coerceIn(1.0, recN.toDouble()).roundToInt()
        var start = 1 + (posFrac * (recN - n)).roundToInt()
        if (shift != 0.0 && rec.sampleInterval > 0) {
            start = (start + (shift / rec.sampleInterval).roundToInt()).coerceIn(1, max(1, recN - n + 1))
        }
        var margin = n / 2
        if (n + 2 * margin > cap) margin = max(if (wideMargin) n / 4 else 16, (cap - n) / 2)
        val first = (start - margin).coerceIn(1, recN)
        val last = (start + n - 1 + margin).coerceIn(first, recN)
        val count = last - first + 1
        val points = if (count <= cap) 0 else cap
        return FetchWindow(first, count, points)
    }

    private suspend fun applyHd() {
        val want = hd && _hdAvailable.value
        if (want == hdApplied) return
        session.command("WAV:POIN:MODE ${if (want) "MEAN" else "PEAK"}")
        hdApplied = want
    }

    private suspend fun applyWindow(): Boolean {
        val s = _settings.value ?: return false
        val rec = (if (recordDirty || _recordInfo.value == null) readRecord() else _recordInfo.value) ?: return false
        val w = computeWindow(rec, s, pointsCap, viewShift)
        applyHd()
        session.commands(listOf("WAV:STAR ${w.start}", "WAV:STOP ${w.start + w.count - 1}", "WAV:POIN ${w.points}"))
        _window.value = w
        windowDirty = false
        return true
    }

    private fun isRollMode(): Boolean {
        val s = _settings.value ?: return false
        val st = _status.value ?: return false
        return s.rollAllowed && s.timeScale >= 0.2 && st.sweep == Sweep.AUTO
    }

    private fun frameTimeoutMs(expectedBytes: Long = pointsCap * (if (hdApplied) 8L else 4L)): Long {
        val rec = _recordInfo.value
        val recordMs = if (rec != null) (rec.count * rec.sampleInterval * 1000.0).toLong() else 1000L
        val transferMs = (expectedBytes * 1000.0 / linkBytesPerSecond.coerceAtLeast(100.0)).toLong()
        // The meter waits for a fresh record up to 1 s plus the record and a quarter of it (at least 1 s more).
        return (2500L + recordMs + recordMs / 4 + transferMs).coerceAtMost(255_000L)
    }

    private suspend fun acquisitionLoop() {
        var frames = 0
        var bytes = 0L
        var rateClock = now()
        var skipped = 0L
        while (currentCoroutineContext().isActive) {
            val t0 = now()
            if (settingsDirty || t0 - lastSettingsMs > 1200) readSettings()
            if (t0 - lastSwapMs > SWAP_INTERVAL_MS) readSwap()
            if (t0 - lastStatusMs > 400) readStatus()
            val st = _status.value
            val stopped = st?.stopped == true

            if (stopped) {
                if (!deepFetched) {
                    // No record yet (STOP before anything was captured, a mode change): ask again.
                    deepFetched = deepFetch()
                    if (!deepFetched) delay(300)
                    windowDirty = true
                } else {
                    delay(120)
                    // A newer record while stopped: a single capture over between two status polls,
                    // or SINGLE pressed on the meter itself. The frame sequence tells.
                    if (deepFetchedSeq >= 0 && now() - lastSeqCheckMs > 400) {
                        lastSeqCheckMs = now()
                        val seq = session.query("ACQ:FRAM?")?.toDoubleOrNull()?.toLong()
                        if (seq != null && seq > 0 && seq != deepFetchedSeq) deepFetched = false
                    }
                }
                continue
            }

            val roll = isRollMode()
            if (roll != rolling) {
                rolling = roll
                windowDirty = true
                session.note(if (roll) ". roll mode" else ". triggered mode")
            }

            val data: ByteArray?
            if (rolling) {
                data = rollFetch()
            } else {
                if (windowDirty || recordDirty) {
                    if (!applyWindow()) {
                        delay(200)
                        continue
                    }
                }
                data = session.queryBlock("WAV:FRAM?", frameTimeoutMs(), before = listOf("WAV:SNAP"))
            }

            if (data == null) {
                skipped++
                nanStreak++
                if (nanStreak == 1 || nanStreak % 10 == 0) {
                    // Usually the record changed (channel toggled, depth or time base changed at the meter).
                    recordDirty = true
                    windowDirty = true
                    settingsDirty = true
                }
                delay(30)
                continue
            }
            nanStreak = 0
            if (interrupted(data)) {
                session.note(". the meter broke off a frame: skipped")
                skipped++
                recordDirty = true
                windowDirty = true
                continue
            }
            val f = Parsers.parseFrameBlock(data, if (rolling) FrameKind.VIEW else FrameKind.WAVE)?.let { logical(it) }
            if (f == null) {
                session.note("! unreadable frame block (${data.size} bytes)")
                skipped++
                windowDirty = true
                continue
            }
            bytes += data.size
            if (f.seq != lastSeq || rolling) {
                lastSeq = f.seq
                _frame.value = f
                frames++
            }

            val now = now()
            // WAV:ENV? walks the whole record on the meter and holds its main loop for about a
            // second (SYST:STAL? on a ZT703S, OpenOSC 0.23.18): fetched once a second it kept the
            // meter busy all the time. Now: soon after the record changed, otherwise every 10 s.
            val overviewAge = now - lastOverviewMs
            val overviewDue = overviewAge > OVERVIEW_INTERVAL_MS || (overviewStale && overviewAge > OVERVIEW_MIN_GAP_MS)
            if (overviewEnabled && _info.value?.hasEnvelope == true && overviewDue) {
                lastOverviewMs = now
                overviewStale = false
                session.queryBlock("WAV:ENV? $OVERVIEW_BUCKETS", frameTimeoutMs())?.let { env ->
                    Parsers.parseFrameBlock(env, FrameKind.ENVELOPE)?.let { _overview.value = logical(it) }
                }
            }
            if (firmwareMeasurementsEnabled && _info.value?.hasMeasure == true && now - lastMeasMs > 300) {
                lastMeasMs = now
                fetchFirmwareMeasurements()
            }
            if (now - rateClock >= 1000) {
                val secs = (now - rateClock) / 1000.0
                _stats.value = EngineStats(frames / secs, bytes / secs, now - t0, skipped)
                frames = 0
                bytes = 0
                rateClock = now
            }
            val spent = now() - t0
            if (spent < minFrameIntervalMs) delay(minFrameIntervalMs - spent)
        }
    }

    /** Roll: the record grows (then slides); fetch its newest screen width each cycle. */
    private suspend fun rollFetch(): ByteArray? {
        val s = _settings.value ?: return null
        val rec = readRecord() ?: return null
        val screenN = if (rec.sampleInterval > 0) (10.0 * s.timeScale / rec.sampleInterval).roundToInt() else rec.count
        val last = rec.count
        if (last < 2) return null
        val first = max(1, last - screenN + 1)
        val count = last - first + 1
        val points = if (count <= pointsCap) 0 else pointsCap
        session.commands(listOf("WAV:STAR $first", "WAV:STOP $last", "WAV:POIN $points"))
        _window.value = FetchWindow(first, count, points)
        windowDirty = true // the triggered window must be restored when roll ends
        return session.queryBlock("WAV:FRAM?", frameTimeoutMs(), before = listOf("WAV:SNAP"))
    }

    /** Stopped: the whole record, raw when it fits, for local zoom and pan. */
    private suspend fun deepFetch(): Boolean {
        // The sequence first: a record that lands meanwhile is fetched once more, never missed.
        deepFetchedSeq = session.query("ACQ:FRAM?")?.toDoubleOrNull()?.toLong() ?: -1L
        val rec = readRecord() ?: return false
        val enabled = _settings.value?.channels?.count { it.enabled } ?: 2
        val budget = deepFetchBudget / max(1, enabled)
        val points = if (rec.count <= budget) 0 else budget
        session.commands(listOf("WAV:STAR 1", "WAV:STOP ${rec.count}", "WAV:POIN $points"))
        val expected = (if (points == 0) rec.count else points * (if (hdApplied) 4 else 2)).toLong() * enabled
        val data = session.queryBlock("WAV:FRAM?", frameTimeoutMs(expected)) ?: return false
        if (interrupted(data)) return false
        val f = Parsers.parseFrameBlock(data, FrameKind.RECORD)?.let { logical(it) } ?: return false
        _record.value = f
        _frame.value = f
        session.note(". record fetched: ${rec.count} samples, ${data.size} bytes")
        return true
    }

    private suspend fun fetchFirmwareMeasurements() {
        val s = _settings.value ?: return
        val out = HashMap<Int, FirmwareMeasurements>()
        for (ch in 1..2) {
            if (!s.channel(ch).enabled) continue
            session.command(physical("WAV:SOUR CHAN$ch"))
            session.query("WAV:MEAS? SCR")?.let { line -> Parsers.parseMeasurements(line)?.let { out[ch] = it } }
        }
        _firmwareMeas.value = out
    }

    private fun now() = System.currentTimeMillis()

    companion object {
        /** Overview refresh while nothing changes; WAV:ENV? stalls the meter's main loop for ~1 s. */
        const val OVERVIEW_INTERVAL_MS = 10_000L

        /** Shortest gap between two overviews after a change. */
        const val OVERVIEW_MIN_GAP_MS = 2_000L

        /** Overview strip resolution: min/max pairs over the whole record (the desktop app uses 400). */
        const val OVERVIEW_BUCKETS = 400

        /** How often the meter's Swap CH1/CH2 setting is read. */
        const val SWAP_INTERVAL_MS = 5_000L

        /** Auto Setup on a slow signal takes long; *OPC? answers when it ends. */
        const val AUTO_SETUP_TIMEOUT_MS = 120_000L

        private val channelName = Regex("CHAN(?:nel)?([12])", RegexOption.IGNORE_CASE)

        /** CHAN1 and CHAN2 exchanged in a command (in its header and its argument). */
        fun swapChannelNames(cmd: String): String =
            channelName.replace(cmd) { m -> m.value.dropLast(1) + if (m.groupValues[1] == "1") "2" else "1" }

        private const val PADDING_BYTES = 64

        /** Whether a block ends in a long run of zero bytes, with something else before it. */
        fun endsInPadding(data: ByteArray): Boolean {
            if (data.size < 4 * PADDING_BYTES) return false
            for (i in data.size - PADDING_BYTES until data.size) if (data[i] != 0.toByte()) return false
            return true
        }

        /** Screen time span for the settings: left and right edge relative to the trigger. */
        fun screenSpan(s: ScopeSettings): Pair<Double, Double> {
            val center = (0.5 - s.triggerPosition / 100.0) * 10.0 * s.timeScale
            return (center - 5 * s.timeScale) to (center + 5 * s.timeScale)
        }

        @Suppress("unused")
        private fun clampInt(v: Int, lo: Int, hi: Int) = min(max(v, lo), hi)
    }
}
