package org.openosc.android

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbManager
import android.view.KeyEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openosc.android.meter.MeterAssistant
import org.openosc.android.transport.BleDevice
import org.openosc.android.transport.BleTransport
import org.openosc.android.transport.TcpTransport
import org.openosc.android.transport.UsbCdcTransport
import org.openosc.android.transport.UsbPermission
import org.openosc.core.analysis.CsvTrace
import org.openosc.core.analysis.FrameProcessor
import org.openosc.core.analysis.MaskReference
import org.openosc.core.analysis.MaskResult
import org.openosc.core.analysis.MaskTest
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.analysis.ProcessingOptions
import org.openosc.core.bode.BodeControl
import org.openosc.core.bode.PhoneSweep
import org.openosc.core.scope.Units
import org.openosc.core.share.LiveAccess
import org.openosc.core.share.LiveServer
import org.openosc.core.share.LiveSnapshot
import org.openosc.core.share.LiveTrace
import org.openosc.core.dmm.Speech
import org.openosc.core.testplan.StepKind
import org.openosc.core.testplan.StepResult
import org.openosc.core.testplan.TestPlanText
import org.openosc.core.testplan.TestRun
import org.openosc.core.demo.DemoInstrument
import org.openosc.core.dmm.MeterControl
import org.openosc.core.dsp.FftWindow
import org.openosc.core.dsp.Measurement
import org.openosc.core.files.FileStore
import org.openosc.core.gen.GeneratorControl
import org.openosc.core.model.Frame
import org.openosc.core.model.FrameKind
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scpi.ScpiSession
import org.openosc.core.scpi.Transport

sealed class Connection {
    data object Idle : Connection()
    data class Connecting(val what: String) : Connection()
    data class Connected(val description: String, val demo: Boolean) : Connection()
    data class Failed(val message: String) : Connection()
}

enum class CursorMode { OFF, TIME, VOLTAGE, BOTH }

/** Display-side options (no effect on the instrument). */
data class ViewOptions(
    val sinc: Boolean = true,
    val persistence: Int = 0,
    val cursors: CursorMode = CursorMode.OFF,
    val cursorT1: Float = 0.3f,
    val cursorT2: Float = 0.7f,
    val cursorV1: Float = 0.35f,
    val cursorV2: Float = 0.65f,
    val cursorChannel: Int = 1,
    val selectedChannel: Int = 1,
    val measurements: List<Measurement> = listOf(Measurement.FREQ, Measurement.VPP, Measurement.RMS, Measurement.DUTY),
    val showMeasurements: Boolean = true,
    val mathScale: Double = 0.0,
    val mathOffset: Double = 0.0,
    val showOverview: Boolean = true,
    val meterOverlay: Boolean = false,
    val resolution: Int = 4096,
    val showInsight: Boolean = true,
    val reference: Boolean = false,
    /** XY mode: CH1 horizontal, CH2 vertical. */
    val xy: Boolean = false,
    /** Channels on a current clamp or another sensor, shown in its unit. */
    val sensors: Map<Int, ChannelSensor> = emptyMap(),
    /** The controls beside the trace on the left, on a wide window. */
    val controlsLeft: Boolean = false,
    /** Points as the mean of all samples behind them, where the meter can send it. */
    val hd: Boolean = false,
    /** RMS values as a level against a reference voltage. */
    val levels: LevelUnit = LevelUnit.VOLT,
)

/** A keyboard shortcut for the system's list of shortcuts (Meta + /). */
class Shortcut(val label: String, val key: Int, val ctrl: Boolean = false)

val KEYBOARD_SHORTCUTS: Map<String, List<Shortcut>> = linkedMapOf(
    "Scope" to listOf(
        Shortcut("Run or stop", KeyEvent.KEYCODE_SPACE),
        Shortcut("Single", KeyEvent.KEYCODE_S),
        Shortcut("Auto setup", KeyEvent.KEYCODE_A),
        Shortcut("Force a trigger", KeyEvent.KEYCODE_F),
        Shortcut("Faster time base", KeyEvent.KEYCODE_EQUALS),
        Shortcut("Slower time base", KeyEvent.KEYCODE_MINUS),
        Shortcut("Select channel 1", KeyEvent.KEYCODE_1),
        Shortcut("Select channel 2", KeyEvent.KEYCODE_2),
        Shortcut("More V/div on the selected channel", KeyEvent.KEYCODE_PAGE_UP),
        Shortcut("Less V/div on the selected channel", KeyEvent.KEYCODE_PAGE_DOWN),
    ),
    "Multimeter" to listOf(
        Shortcut("Hold", KeyEvent.KEYCODE_H),
        Shortcut("Relative", KeyEvent.KEYCODE_R),
        Shortcut("Capture the reading", KeyEvent.KEYCODE_C),
    ),
    "Tabs" to listOf("Scope", "Meter", "Generator", "Bode", "Tools").mapIndexed { i, name -> Shortcut(name, KeyEvent.KEYCODE_1 + i, ctrl = true) },
)

data class MaskOptions(
    val enabled: Boolean = false,
    val toleranceDiv: Double = 0.4,
    val stopOnFail: Boolean = true,
    val beep: Boolean = true,
)

data class MaskStats(val tested: Int = 0, val failed: Int = 0, val lastFailAtMs: Long? = null, val last: MaskResult? = null)

/** The odd-frame hunter: no reference needed, it learns what normal frames look like. */
data class HuntOptions(val enabled: Boolean = false, val sensitivity: Double = 6.0, val stopOnFind: Boolean = false, val beep: Boolean = true)

data class HuntFinding(val anomaly: org.openosc.core.analysis.Anomaly, val frame: Frame)

data class HuntState(val checked: Int = 0, val learning: Double = 0.0, val relearned: Int = 0, val findings: List<HuntFinding> = emptyList())

/** A measurement followed over time. */
data class TrendTarget(val channel: Int, val measurement: Measurement)

/** Limits on the followed measurement: every frame outside them is counted, with an alarm. */
data class TrendLimits(val low: Double? = null, val high: Double? = null, val beep: Boolean = true, val stop: Boolean = false) {
    fun outside(v: Double) = (low != null && v < low) || (high != null && v > high)

    /** How far [v] lies outside the band (0 inside). */
    fun excess(v: Double) = maxOf(low?.let { it - v } ?: 0.0, high?.let { v - it } ?: 0.0, 0.0)
}

data class LimitStats(val outside: Int = 0, val checked: Int = 0, val worst: Double? = null, val lastAt: Long? = null)

/** A frozen copy of a trace shown behind the live one (REF). */
class ReferenceTrace(val channel: Int, val t0: Double, val dt: Double, val v: FloatArray)

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("openosc", Context.MODE_PRIVATE)

    private val _connection = MutableStateFlow<Connection>(Connection.Idle)
    val connection: StateFlow<Connection> = _connection

    private val _engine = MutableStateFlow<ScopeEngine?>(null)
    val engine: StateFlow<ScopeEngine?> = _engine
    private val _meter = MutableStateFlow<MeterControl?>(null)
    val meter: StateFlow<MeterControl?> = _meter
    private val _generator = MutableStateFlow<GeneratorControl?>(null)
    val generator: StateFlow<GeneratorControl?> = _generator
    private val _session = MutableStateFlow<ScpiSession?>(null)
    val session: StateFlow<ScpiSession?> = _session
    private val _bode = MutableStateFlow<BodeControl?>(null)
    val bode: StateFlow<BodeControl?> = _bode
    private val _phoneSweep = MutableStateFlow<PhoneSweep?>(null)
    val phoneSweep: StateFlow<PhoneSweep?> = _phoneSweep

    /** A guided test procedure in progress; [version] changes with every step so the UI follows. */
    class TestRunView(val run: TestRun, val version: Int)
    val testPlanText = MutableStateFlow(prefs.getString("testPlan", null) ?: TestPlanText.EXAMPLE)
    /** Addresses of the live page while it is shared to browsers on the network, else empty. */
    val liveUrls = MutableStateFlow<List<String>>(emptyList())
    private var liveServer: LiveServer? = null
    /** Who may open the live page: a new key each time, the user's own key, or no key at all. */
    val liveAccess = MutableStateFlow(
        prefs.getString("liveAccess", null)?.let { a -> LiveAccess.entries.firstOrNull { it.name == a } } ?: LiveAccess.RANDOM,
    )
    /** The user's own key (LiveAccess.FIXED), kept across restarts. */
    val liveKey = MutableStateFlow(prefs.getString("liveKey", null) ?: "")
    private val _testRun = MutableStateFlow<TestRunView?>(null)
    val testRun: StateFlow<TestRunView?> = _testRun
    private var testJob: Job? = null
    private val _files = MutableStateFlow<FileStore?>(null)
    val files: StateFlow<FileStore?> = _files

    /** Spoken readings, auto-capture, continuity alert, statistics and logging for the DMM. */
    val assistant = MeterAssistant(app, viewModelScope).also { a ->
        a.update {
            it.copy(
                conversion = org.openosc.core.dmm.Conversion.decode(prefs.getString("conversion", null)),
                fahrenheit = prefs.getBoolean("fahrenheit", false),
            )
        }
    }

    private val dbcFile = java.io.File(app.filesDir, "can.dbc")

    /** The CAN database that names the decoded messages, kept for the next time. */
    val dbc = MutableStateFlow<org.openosc.core.analysis.Dbc?>(null)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (dbcFile.exists()) dbc.value = org.openosc.core.analysis.Dbc.parse(dbcFile.readText())
            } catch (_: java.io.IOException) {
                // Unreadable: decoding goes on without names.
            }
        }
    }

    /** Takes a .dbc file; returns what to tell the user. */
    fun loadDbc(bytes: ByteArray): String {
        // The format has no encoding of its own; its tools write Latin-1 (for the ° in a unit).
        val d = org.openosc.core.analysis.Dbc.parse(String(bytes, Charsets.ISO_8859_1))
        if (d.messages.isEmpty()) return "No CAN messages in this file"
        dbc.value = d
        viewModelScope.launch(Dispatchers.IO) {
            try {
                dbcFile.writeText(String(bytes, Charsets.ISO_8859_1))
            } catch (e: java.io.IOException) {
                appendLog("! CAN database not kept: ${e.message}")
            }
        }
        return "Read ${d.messages.size} messages"
    }

    fun clearDbc() {
        dbc.value = null
        viewModelScope.launch(Dispatchers.IO) { dbcFile.delete() }
    }

    /** The multimeter's unit conversion, kept for the next time. */
    fun setConversion(c: org.openosc.core.dmm.Conversion) {
        assistant.update { it.copy(conversion = c) }
        prefs.edit().putString("conversion", c.encode()).apply()
    }

    fun setFahrenheit(on: Boolean) {
        assistant.update { it.copy(fahrenheit = on) }
        prefs.edit().putBoolean("fahrenheit", on).apply()
    }


    val processing = MutableStateFlow(loadProcessing())
    val view = MutableStateFlow(loadView())

    private val _processed = MutableStateFlow<ProcessedFrame?>(null)
    val processed: StateFlow<ProcessedFrame?> = _processed

    /** Local view window (seconds, trigger-relative) while stopped; null follows the instrument. */
    val localWindow = MutableStateFlow<Pair<Double, Double>?>(null)

    /** Scope setups saved on the phone by name. */
    val setups = MutableStateFlow(org.openosc.core.scope.ScopeSetup.decodeAll(prefs.getString("setups", null)))

    /** Saves the instrument's current setup as [name] (replacing one of that name). */
    fun saveSetup(name: String): Boolean {
        val e = _engine.value ?: return false
        val st = e.settings.value ?: return false
        val setup = org.openosc.core.scope.ScopeSetup(name.trim().ifEmpty { "Setup ${setups.value.size + 1}" }, st, e.status.value?.sweep)
        val list = setups.value.filter { it.name != setup.name } + setup
        setups.value = list
        prefs.edit().putString("setups", org.openosc.core.scope.ScopeSetup.encodeAll(list)).apply()
        return true
    }

    fun recallSetup(setup: org.openosc.core.scope.ScopeSetup) {
        _engine.value?.let { setup.apply(it) }
    }

    fun deleteSetup(name: String) {
        val list = setups.value.filter { it.name != name }
        setups.value = list
        prefs.edit().putString("setups", org.openosc.core.scope.ScopeSetup.encodeAll(list)).apply()
    }

    /** Search matches to mark on the plot (start, width) and the selected one. */
    val searchMarks = MutableStateFlow<Pair<List<Pair<Double, Double?>>, Int>>(emptyList<Pair<Double, Double?>>() to -1)

    val reference = MutableStateFlow<List<ReferenceTrace>>(emptyList())

    /** Pass/fail against the REF waveform. */
    val mask = MutableStateFlow(MaskOptions())
    val maskStats = MutableStateFlow(MaskStats())
    /** The guided check on screen (its title and verdict), for the footer of a shared picture. */
    val lastCheck = MutableStateFlow<Pair<String, org.openosc.core.analysis.CheckResult>?>(null)
    val hunt = MutableStateFlow(HuntOptions())
    val huntState = MutableStateFlow(HuntState())
    private val hunter = org.openosc.core.analysis.AnomalyHunter()
    private var huntSettings: Any? = null

    /** One measurement followed over time, with phone timestamps. */
    val trendTarget = MutableStateFlow<TrendTarget?>(null)
    val trend = MutableStateFlow<List<Pair<Long, Double>>>(emptyList())
    val trendLimits = MutableStateFlow(TrendLimits())
    val limitStats = MutableStateFlow(LimitStats())
    private var lastLimitAlert = 0L

    /** The last frames kept on the phone, to look back after something happened. */
    private val history = ArrayDeque<Frame>()
    private var lastSeq = -1L
    val historySize = MutableStateFlow(0)
    val historyIndex = MutableStateFlow<Int?>(null)

    /** A frame from the history shown instead of the live one; null shows live. */
    val frozen = MutableStateFlow<ProcessedFrame?>(null)
    private val historyProcessor = FrameProcessor()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    val lastHost = MutableStateFlow(prefs.getString("host", "192.168.4.1") ?: "192.168.4.1")

    /** Wireless Modules found by the last Bluetooth search. */
    val bleDevices = MutableStateFlow<List<BleDevice>>(emptyList())
    val bleScanning = MutableStateFlow(false)
    val bleError = MutableStateFlow<String?>(null)

    // Picture-in-picture: the floating window shows the meter reading or the trace.
    enum class PipContent { METER, SCOPE }
    val pip = MutableStateFlow(false)
    val pipContent = MutableStateFlow(PipContent.SCOPE)
    /** Float automatically when the user leaves the app (home button) while connected. */
    val autoFloat = MutableStateFlow(prefs.getBoolean("autoFloat", false))
    val pipRequests = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The tab on screen (SCOPE, METER, …), for the volume-key remote. */
    val activeTab = MutableStateFlow("SCOPE")
    /** Volume keys (or a Bluetooth camera-shutter remote) control the scope and meter. */
    val volumeKeys = MutableStateFlow(prefs.getBoolean("volumeKeys", false))
    private var scanJob: Job? = null

    private var linkScope: CoroutineScope? = null
    private var connectJob: Job? = null
    private val processor = FrameProcessor()

    init {
        // Long measurements keep the app in the foreground (service and notification) so they
        // go on with the screen off.
        viewModelScope.launch(Dispatchers.Default) {
            var last: String? = null
            while (true) {
                val text = longMeasurementStatus()
                if (text != last) {
                    MeasurementService.update(getApplication(), text)
                    last = text
                }
                kotlinx.coroutines.delay(1000)
            }
        }
        viewModelScope.launch {
            val frames = _engine.flatMapLatest { e -> e?.frame ?: flowOf<Frame?>(null) }
            combine(frames, processing) { f, o -> f to o }.conflate().collectLatest { (f, o) ->
                if (f == null) {
                    _processed.value = null
                    return@collectLatest
                }
                val p = withContext(Dispatchers.Default) {
                    try {
                        processor.process(f, o)
                    } catch (e: Exception) {
                        appendLog("! processing: ${e.message}")
                        null
                    }
                }
                _processed.value = p
                if (p != null) afterFrame(f, p)
            }
        }
    }

    private fun afterFrame(f: Frame, p: ProcessedFrame) {
        if (f.kind == FrameKind.RECORD || f.seq == lastSeq) return
        lastSeq = f.seq
        _testRun.value?.run?.let { run -> run.offerScope(p.measurements)?.let { onTestResult(run, it) } }
        history.addLast(f)
        while (history.size > HISTORY_FRAMES) history.removeFirst()
        historySize.value = history.size

        val m = mask.value
        val refs = reference.value
        val settings = _engine.value?.settings?.value
        if (m.enabled && refs.isNotEmpty() && settings != null && f.kind == FrameKind.WAVE) {
            val r = MaskTest.check(
                p.traces,
                refs.map { MaskReference(it.channel, it.t0, it.dt, it.v) },
                { ch -> settings.channel(ch.coerceIn(1, 2)).scale },
                m.toleranceDiv,
            )
            if (r != null) {
                val st = maskStats.value
                val failed = !r.pass
                maskStats.value = MaskStats(st.tested + 1, st.failed + if (failed) 1 else 0, if (failed) System.currentTimeMillis() else st.lastFailAtMs, r)
                if (failed) {
                    if (m.beep) assistant.alert()
                    if (m.stopOnFail) {
                        _engine.value?.stopAcquisition()
                        appendLog(". mask test failed: stopped on the failing frame")
                    }
                }
            }
        }

        val h = hunt.value
        if (h.enabled && f.kind == FrameKind.WAVE) {
            // Any change of the scope's settings is a new normal: learn again.
            if (settings != huntSettings) {
                huntSettings = settings
                hunter.reset()
            }
            hunter.sensitivity = h.sensitivity
            val a = hunter.offer(f.seq, p.traces, p.measurements)
            val st = huntState.value
            huntState.value = st.copy(
                checked = hunter.checked,
                learning = hunter.learnProgress,
                relearned = hunter.relearned,
                findings = if (a != null) (listOf(HuntFinding(a, f)) + st.findings).take(HUNT_FINDINGS) else st.findings,
            )
            if (a != null) {
                appendLog(". odd frame: ${a.text}")
                if (h.beep) assistant.alert()
                if (h.stopOnFind) _engine.value?.stopAcquisition()
            }
        }

        trendTarget.value?.let { t ->
            p.measurements[t.channel]?.get(t.measurement)?.let { v ->
                val now = System.currentTimeMillis()
                trend.value = (trend.value + (now to v)).takeLast(3000)
                val lim = trendLimits.value
                if (lim.low != null || lim.high != null) {
                    val st = limitStats.value
                    if (lim.outside(v)) {
                        val worst = st.worst?.takeIf { lim.excess(it) >= lim.excess(v) } ?: v
                        limitStats.value = LimitStats(st.outside + 1, st.checked + 1, worst, now)
                        appendLog(". ${chNameOf(t.channel)} ${t.measurement.label} outside the limits: $v")
                        if (lim.beep && now - lastLimitAlert > 1000) {
                            lastLimitAlert = now
                            assistant.alert()
                        }
                        if (lim.stop) _engine.value?.stopAcquisition()
                    } else {
                        limitStats.value = st.copy(checked = st.checked + 1)
                    }
                }
            }
        }
    }

    /** Shows frame [index] of the history (0 = oldest), or live again with null. */
    fun showHistory(index: Int?) {
        historyIndex.value = index
        if (index == null) {
            frozen.value = null
            return
        }
        val f = history.elementAtOrNull(index) ?: return
        val o = processing.value.copy(averaging = 1)
        viewModelScope.launch {
            frozen.value = withContext(Dispatchers.Default) {
                try {
                    historyProcessor.process(f, o)
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    fun clearHistory() {
        history.clear()
        historySize.value = 0
        showHistory(null)
    }

    fun setTrend(target: TrendTarget?) {
        if (target != trendTarget.value) trendLimits.value = trendLimits.value.copy(low = null, high = null)
        trendTarget.value = target
        trend.value = emptyList()
        limitStats.value = LimitStats()
    }

    fun setTrendLimits(l: TrendLimits) {
        trendLimits.value = l
        limitStats.value = LimitStats()
    }

    private fun chNameOf(ch: Int) = "CH$ch"

    fun resetMask() {
        maskStats.value = MaskStats()
    }

    fun setHunt(options: HuntOptions) {
        val was = hunt.value
        hunt.value = options
        if (options.enabled && !was.enabled) resetHunt()
    }

    fun resetHunt() {
        hunter.reset()
        huntSettings = null
        huntState.value = HuntState()
    }

    /** Freezes the plot on an odd frame the hunter kept (null: live again). */
    fun showFinding(finding: HuntFinding?) {
        if (finding == null) {
            showHistory(null)
            return
        }
        val o = processing.value.copy(averaging = 1)
        viewModelScope.launch {
            frozen.value = withContext(Dispatchers.Default) {
                try {
                    historyProcessor.process(finding.frame, o)
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    fun connectDemo() = connect("Demo") { DemoInstrument() }

    fun connectWifi(host: String) {
        val h = host.trim()
        prefs.edit().putString("host", h).apply()
        lastHost.value = h
        // "host:port" reaches another port, such as the firmware emulator on a PC.
        val address = org.openosc.core.scpi.HostPort.parse(h, TcpTransport.DEFAULT_PORT) ?: org.openosc.core.scpi.HostPort(h, TcpTransport.DEFAULT_PORT)
        connect("Wi-Fi $h") { TcpTransport.connect(address.host, address.port) }
    }

    fun connectUsb() {
        val ctx = getApplication<Application>()
        val manager = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = UsbCdcTransport.findDevice(manager)
        if (device == null) {
            _connection.value = Connection.Failed("No OpenOSC instrument on USB. Connect it with a USB-C cable (OTG).")
            return
        }
        connect("USB") {
            if (!UsbPermission.request(ctx, manager, device)) throw IllegalStateException("USB access was not allowed")
            UsbCdcTransport.open(manager, device).also {
                usbConnectedAt = System.currentTimeMillis()
                appendLog(". USB opened: ${device.productName ?: "?"} (${device.deviceName})")
            }
        }
    }

    fun scanBle() {
        if (bleScanning.value) return
        bleError.value = null
        bleDevices.value = emptyList()
        bleScanning.value = true
        scanJob = viewModelScope.launch {
            try {
                BleTransport.scan(getApplication(), bleDevices)
                if (bleDevices.value.isEmpty()) bleError.value = "No Wireless Module found. Turn on Bluetooth LE in the meter's Wireless menu."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                bleError.value = e.message ?: e.javaClass.simpleName
            } finally {
                bleScanning.value = false
            }
        }
    }

    fun connectBle(device: BleDevice) {
        scanJob?.cancel()
        prefs.edit().putString("ble", device.address).putString("bleName", device.name).apply()
        connect("Bluetooth ${device.name}") { BleTransport.connect(getApplication(), device.address, device.name) }
    }

    /** The module used last time, to reconnect without a search. */
    fun lastBle(): BleDevice? {
        val a = prefs.getString("ble", null) ?: return null
        return BleDevice(prefs.getString("bleName", null) ?: a, a, 0)
    }

    fun usbAvailable(): Boolean {
        val manager = getApplication<Application>().getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        return UsbCdcTransport.findDevice(manager) != null
    }

    private var lastAttempt: Pair<String, suspend () -> Transport>? = null

    /** Repeats the last connection attempt (same link, same address). */
    fun retry() {
        val a = lastAttempt ?: return
        _connection.value = Connection.Idle
        connect(a.first, a.second)
    }

    val canRetry: Boolean get() = lastAttempt != null

    private fun connect(label: String, open: suspend () -> Transport) {
        lastAttempt = label to open
        disconnect()
        _connection.value = Connection.Connecting(label)
        connectJob = viewModelScope.launch {
            try {
                val transport = withContext(Dispatchers.IO) { open() }
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                linkScope = scope
                val session = ScpiSession(transport)
                _session.value = session
                scope.launch { session.log.collect { appendLog(it) } }
                scope.launch { session.errors.collect { appendLog("! $it") } }
                val engine = ScopeEngine(session, scope)
                engine.pointsCap = view.value.resolution
                engine.hd = view.value.hd
                engine.wideMargin = processing.value.channelFilters.isNotEmpty()
                if (transport is BleTransport) {
                    // Bluetooth LE moves a few kB/s: small frames, a modest record fetch, no overview.
                    engine.pointsCap = 512
                    engine.deepFetchBudget = 16_384
                    engine.overviewEnabled = false
                    engine.linkBytesPerSecond = 6_000.0
                } else if (transport is TcpTransport) {
                    engine.linkBytesPerSecond = 300_000.0
                }
                val safe = safeConnect.value && transport !is DemoInstrument
                safeLink = safe
                demoLink = transport is DemoInstrument
                if (safe) {
                    engine.pointsCap = minOf(engine.pointsCap, 1000)
                    engine.deepFetchBudget = minOf(engine.deepFetchBudget, 16_384)
                    engine.overviewEnabled = false
                    engine.firmwareMeasurementsEnabled = false
                    engine.minFrameIntervalMs = 250
                    appendLog(". safe connection: small frames, about 4 per second, no multimeter")
                }
                _engine.value = engine
                _meter.value = MeterControl(session, scope)
                _generator.value = GeneratorControl(session, scope)
                _bode.value = BodeControl(session, scope)
                _phoneSweep.value = PhoneSweep(session, engine, scope).also { ps ->
                    ps.onFinished = {
                        if (transport is DemoInstrument) engine.command("DEMO:PART OFF")
                        _generator.value?.refresh()
                    }
                }
                _files.value = FileStore(session)
                assistant.attach(_meter.value!!)
                engine.start()
                _connection.value = Connection.Connected(transport.description, transport is DemoInstrument)
                // Shared when the app last had a meter: shared again, at the same address unless the key is random.
                if (prefs.getBoolean("liveShare", false)) setLiveShare(true, remember = false)
                scope.launch {
                    engine.state.collect { st ->
                        if (st is org.openosc.core.scope.EngineState.Failed) {
                            _connection.value = Connection.Failed(st.message)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _connection.value = Connection.Failed(e.message ?: e.javaClass.simpleName)
                appendLog("! connect failed: ${e.message}")
            }
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        setLiveShare(false, remember = false)
        assistant.detach()
        _generator.value?.stopSweep()
        _bode.value?.stop()
        _phoneSweep.value?.stop()
        _meter.value?.stop()
        _engine.value?.stop()
        _session.value?.let { s ->
            // Leave parallel mode as we found it on the instrument's side: best effort.
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
        linkScope?.cancel()
        linkScope = null
        _engine.value = null
        _meter.value = null
        _generator.value = null
        _bode.value = null
        _phoneSweep.value = null
        _files.value = null
        _session.value = null
        _processed.value = null
        localWindow.value = null
        processor.resetAveraging()
        clearHistory()
        lastSeq = -1L
        if (_connection.value !is Connection.Failed) _connection.value = Connection.Idle
    }

    fun clearFailure() {
        if (_connection.value is Connection.Failed) {
            disconnect()
            _connection.value = Connection.Idle
        }
    }

    fun updateView(change: (ViewOptions) -> ViewOptions) {
        val old = view.value
        val v = change(old)
        view.value = v
        if (v.resolution != old.resolution) {
            if (_session.value?.description?.startsWith("Bluetooth") != true) _engine.value?.pointsCap = v.resolution
            prefs.edit().putInt("resolution", v.resolution).apply()
        }
        if (v.hd != old.hd) _engine.value?.hd = v.hd
        if (v.sinc != old.sinc) prefs.edit().putBoolean("sinc", v.sinc).apply()
        saveView(v)
    }

    fun updateProcessing(change: (ProcessingOptions) -> ProcessingOptions) {
        val o = change(processing.value)
        processing.value = o
        _engine.value?.wideMargin = o.channelFilters.isNotEmpty()
        prefs.edit()
            .putInt("averaging", o.averaging)
            .putString("fftWindow", o.fftWindow.name)
            .putBoolean("measure", o.measure)
            .putString("timebasePpm", o.timebasePpm.toString())
            .apply()
    }

    /**
     * Calibrates the meter's time base: [measuredHz] is a reference clock of [referenceHz] as the
     * app measures it now (with the present correction). Returns the new correction in ppm, or
     * null when the two are too far apart to be the same clock.
     */
    fun calibrateTimebase(measuredHz: Double, referenceHz: Double): Double? {
        if (measuredHz <= 0 || referenceHz <= 0) return null
        val k = (1 + processing.value.timebasePpm * 1e-6) * measuredHz / referenceHz
        val ppm = (k - 1) * 1e6
        if (kotlin.math.abs(ppm) > 2000) return null
        updateProcessing { it.copy(timebasePpm = ppm) }
        appendLog(". time base calibrated: %+.3f ppm".format(java.util.Locale.ROOT, ppm))
        return ppm
    }

    // The display choices survive a restart; analysis that costs time (FFT, decoders, math) starts off.
    private fun loadView(): ViewOptions {
        val d = ViewOptions()
        val names = prefs.getString("measurements", null)
        val list = names?.split(',')?.mapNotNull { n -> Measurement.entries.firstOrNull { it.name == n } }
        return d.copy(
            resolution = prefs.getInt("resolution", d.resolution),
            sinc = prefs.getBoolean("sinc", d.sinc),
            persistence = prefs.getInt("persistence", d.persistence),
            measurements = if (list.isNullOrEmpty()) d.measurements else list,
            showMeasurements = prefs.getBoolean("showMeasurements", d.showMeasurements),
            showOverview = prefs.getBoolean("showOverview", d.showOverview),
            showInsight = prefs.getBoolean("showInsight", d.showInsight),
            controlsLeft = prefs.getBoolean("controlsLeft", d.controlsLeft),
            hd = prefs.getBoolean("hd", d.hd),
            levels = LevelUnit.entries.firstOrNull { it.name == prefs.getString("levels", null) } ?: d.levels,
            meterOverlay = prefs.getBoolean("meterOverlay", d.meterOverlay),
            sensors = (1..2).mapNotNull { ch -> ChannelSensor.decode(prefs.getString("sensor$ch", null))?.let { ch to it } }.toMap(),
        )
    }

    private fun saveView(v: ViewOptions) {
        prefs.edit()
            .putInt("persistence", v.persistence)
            .putString("measurements", v.measurements.joinToString(",") { it.name })
            .putBoolean("showMeasurements", v.showMeasurements)
            .putBoolean("showOverview", v.showOverview)
            .putBoolean("showInsight", v.showInsight)
            .putBoolean("controlsLeft", v.controlsLeft)
            .putBoolean("hd", v.hd)
            .putString("levels", v.levels.name)
            .putBoolean("meterOverlay", v.meterOverlay)
            .putString("sensor1", v.sensors[1]?.encode())
            .putString("sensor2", v.sensors[2]?.encode())
            .apply()
    }

    private fun loadProcessing(): ProcessingOptions {
        val d = ProcessingOptions()
        return d.copy(
            averaging = prefs.getInt("averaging", d.averaging),
            fftWindow = prefs.getString("fftWindow", null)?.let { n -> FftWindow.entries.firstOrNull { it.name == n } } ?: d.fftWindow,
            measure = prefs.getBoolean("measure", d.measure),
            timebasePpm = prefs.getString("timebasePpm", null)?.toDoubleOrNull() ?: d.timebasePpm,
        )
    }

    fun captureReference() {
        val p = _processed.value ?: return
        reference.value = p.traces.values.filter { it.channel in 1..2 }.map { ReferenceTrace(it.channel, it.t0, it.dt, it.samples().copyOf()) }
        updateView { it.copy(reference = true) }
    }

    /** Shows waveforms from a CSV file (a meter capture or an earlier export) as REF traces. */
    fun loadReference(traces: List<CsvTrace>): Int {
        val refs = traces.filter { it.channel in 1..2 }.map { ReferenceTrace(it.channel, it.t0, it.dt, it.v) }
        reference.value = refs
        updateView { it.copy(reference = refs.isNotEmpty()) }
        return refs.size
    }

    fun clearReference() {
        reference.value = emptyList()
        updateView { it.copy(reference = false) }
    }

    private val logClock = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT)

    /** Adds a line with the phone's time, so a log shows when the link went away. */
    fun appendLog(line: String) {
        val stamped = synchronized(logClock) { logClock.format(java.util.Date()) } + " " + line
        _log.update { cur -> if (cur.size >= 2000) cur.drop(500) + stamped else cur + stamped }
    }

    /** The whole log as text, with the app version and phone model on top, for a bug report. */
    fun logReport(): String = buildString {
        append("OpenOSC Android ${org.openosc.android.BuildConfig.VERSION_NAME}\n")
        append("Phone: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\n")
        append("Safe connection: ${if (safeConnect.value) "on" else "off"}, multimeter next to the scope: ${if (meterParallel.value) "allowed" else "off"}\n")
        engine.value?.info?.value?.let { append("Instrument: $it\n") }
        append("\n")
        _log.value.forEach { append(it).append('\n') }
    }

    /**
     * Safe connection: the least traffic that still shows a trace. No multimeter (no parallel
     * mode), no overview strip or firmware measurements, small frames at about 4 per second.
     * For a meter that drops the link or restarts while the app talks to it.
     */
    val safeConnect = MutableStateFlow(prefs.getBoolean("safeConnect", false))

    fun setSafeConnect(on: Boolean) {
        safeConnect.value = on
        prefs.edit().putBoolean("safeConnect", on).apply()
    }

    /**
     * Multimeter next to the scope (the firmware's parallel mode, SYST:PAR ON). Off by default:
     * turning the DMM on while the scope runs restarted a ZT703S powered from a phone.
     */
    val meterParallel = MutableStateFlow(prefs.getBoolean("meterParallel", false))

    fun setMeterParallel(on: Boolean) {
        meterParallel.value = on
        prefs.edit().putBoolean("meterParallel", on).apply()
        appendLog(if (on) ". multimeter next to the scope allowed (SYST:PAR ON)" else ". multimeter next to the scope off")
        if (!on) _meter.value?.stop()
    }

    /** The present link is the demo instrument. */
    @Volatile
    private var demoLink = false

    /** The present link was opened as a safe connection. */
    @Volatile
    private var safeLink = false

    // Crash-loop guard: a meter that restarts re-enumerates on USB, and plugging in connects at
    // once, so a meter that restarts because of the app would restart again and again.
    private var usbConnectedAt = 0L
    private var quickUsbDrops = 0

    /** Called when Android reports the meter left the USB bus. */
    fun onUsbDetached() {
        val c = _connection.value
        val since = if (usbConnectedAt > 0) System.currentTimeMillis() - usbConnectedAt else -1L
        appendLog("! USB device detached" + if (since >= 0) " ${since / 1000.0} s after connecting" else "")
        if (since in 0..30_000) quickUsbDrops++ else quickUsbDrops = 0
        usbConnectedAt = 0L
        if (c is Connection.Connected || c is Connection.Connecting) {
            if (_session.value?.description?.startsWith("USB") == true || c is Connection.Connecting) {
                disconnect()
                _connection.value = Connection.Failed(
                    "The meter left the USB bus" + (if (since >= 0) " ${since / 1000} s after connecting" else "") +
                        ". It may have restarted. Try the safe connection, and share the log if it happens again.",
                )
            }
        }
    }

    fun onUsbAttached() {
        appendLog(". USB device attached")
    }

    /** Whether plugging in may connect by itself: not after two quick drops in a row. */
    fun autoConnectAllowed(): Boolean = quickUsbDrops < 2

    fun requestPip(content: PipContent) {
        pipContent.value = content
        pipRequests.tryEmit(Unit)
    }

    fun setPip(on: Boolean) {
        pip.value = on
        meterNeeded(false)
    }

    fun setAutoFloat(on: Boolean) {
        autoFloat.value = on
        prefs.edit().putBoolean("autoFloat", on).apply()
    }

    fun setVolumeKeys(on: Boolean) {
        volumeKeys.value = on
        prefs.edit().putBoolean("volumeKeys", on).apply()
    }

    /** Whether the volume keys belong to the app right now (connected, on the scope or meter). */
    fun volumeKeysActive(): Boolean =
        volumeKeys.value && connection.value is Connection.Connected && !pip.value && activeTab.value in setOf("SCOPE", "METER")

    /**
     * A volume key press (or a shutter remote, which sends volume up). Scope: up = run/stop,
     * down = single. Meter: up = hold, down = capture the reading as a test point.
     */
    fun onVolumeKey(up: Boolean): Boolean {
        if (!volumeKeysActive()) return false
        when (activeTab.value) {
            "SCOPE" -> {
                val e = _engine.value ?: return false
                if (up) {
                    if (e.status.value?.stopped == true) e.run() else e.stopAcquisition()
                } else {
                    e.single()
                }
            }
            "METER" -> if (up) assistant.toggleHold() else assistant.captureNow()
            // A running test procedure: up answers yes (or skips a measured step), down answers no (or goes back).
            "TOOLS" -> {
                val run = _testRun.value?.run?.takeIf { !it.done } ?: return false
                if (run.current?.kind == StepKind.CHECK) testAnswer(up) else if (up) testSkip() else testBack()
            }
            else -> return false
        }
        return true
    }

    /** Tabs asked for with a keyboard shortcut, by name. */
    val tabRequests = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)

    /**
     * A key of a real keyboard that no text field or button took. Returns false for a key
     * without a meaning on the current tab. The list for the user is [KEYBOARD_SHORTCUTS].
     */
    fun onKeyboard(code: Int, ctrl: Boolean): Boolean {
        if (connection.value !is Connection.Connected || pip.value) return false
        if (ctrl) {
            val tab = listOf("SCOPE", "METER", "GENERATOR", "BODE", "TOOLS").getOrNull(code - KeyEvent.KEYCODE_1) ?: return false
            return tabRequests.tryEmit(tab)
        }
        val e = _engine.value ?: return false
        when (activeTab.value) {
            "SCOPE" -> when (code) {
                KeyEvent.KEYCODE_SPACE -> if (e.status.value?.stopped == true) e.run() else e.stopAcquisition()
                KeyEvent.KEYCODE_S -> e.single()
                KeyEvent.KEYCODE_A -> e.autoSetup()
                KeyEvent.KEYCODE_F -> e.forceTrigger()
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> e.stepTimeScale(-1)
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> e.stepTimeScale(+1)
                KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2 -> {
                    val ch = code - KeyEvent.KEYCODE_0
                    updateView { it.copy(selectedChannel = ch) }
                    if (e.settings.value?.channel(ch)?.enabled == false) e.setChannelEnabled(ch, true)
                }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN -> {
                    val ch = view.value.selectedChannel
                    if (ch !in 1..2) return false
                    e.stepChannelScale(ch, if (code == KeyEvent.KEYCODE_PAGE_UP) +1 else -1)
                }
                else -> return false
            }
            "METER" -> when (code) {
                KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_H -> assistant.toggleHold()
                KeyEvent.KEYCODE_R -> assistant.toggleRelative()
                KeyEvent.KEYCODE_C -> assistant.captureNow()
                else -> return false
            }
            else -> return false
        }
        return true
    }

    // ------------------------------------------------------------------ live view in a browser

    /** [remember]: the user's own switch, so sharing comes back after a restart or a reconnect. */
    fun setLiveShare(on: Boolean, remember: Boolean = true) {
        if (remember) prefs.edit().putBoolean("liveShare", on).apply()
        if (on) {
            val srv = liveServer ?: LiveServer({ liveSnapshot() }, liveKeyNow()).also { liveServer = it }
            val port = try {
                srv.start(8080)
            } catch (e: Exception) {
                appendLog("! live view: ${e.message}")
                return
            }
            liveUrls.value = LiveServer.localAddresses().map { "http://$it:$port${srv.path}" }
                .ifEmpty { listOf("http://<phone address>:$port${srv.path} (join a Wi-Fi network or turn on the hotspot)") }
        } else {
            liveServer?.stop()
            liveServer = null
            liveUrls.value = emptyList()
        }
    }

    fun liveRequests(): Long = liveServer?.requests ?: 0

    /** The key the next start of sharing uses; a FIXED access without a usable key gets one, kept. */
    private fun liveKeyNow(): String? {
        val key = LiveServer.keyFor(liveAccess.value, liveKey.value)
        if (liveAccess.value == LiveAccess.FIXED && key != null && key != liveKey.value) {
            liveKey.value = key
            prefs.edit().putString("liveKey", key).apply()
        }
        return key
    }

    fun setLiveAccess(access: LiveAccess) {
        if (access == liveAccess.value) return
        liveAccess.value = access
        prefs.edit().putString("liveAccess", access.name).apply()
        restartLiveShare()
    }

    /** False (nothing changed) for a key that cannot go into an address: 4 to 32 of a-z, A-Z, 0-9, - _ . */
    fun setLiveKey(key: String): Boolean {
        val k = key.trim()
        if (!LiveServer.validKey(k)) return false
        if (k == liveKey.value) return true
        liveKey.value = k
        prefs.edit().putString("liveKey", k).apply()
        if (liveAccess.value == LiveAccess.FIXED) restartLiveShare()
        return true
    }

    /** A new key or access applies at once: the server starts again with it, on the same port. */
    private fun restartLiveShare() {
        if (liveServer?.running != true) return
        liveServer?.stop()
        liveServer = null
        setLiveShare(true, remember = false)
    }

    /** The latest frame and readings for the browser (called on the server's threads). */
    private fun liveSnapshot(): LiveSnapshot? {
        val p = _processed.value ?: return null
        val s = _engine.value?.settings?.value
        val info = _engine.value?.info?.value
        val math = org.openosc.core.analysis.MATH_CHANNEL
        val colors = mapOf(1 to "#FFD54F", 2 to "#4DD0E1", math to "#F06292")
        val traces = p.traces.toSortedMap().mapNotNull { (ch, t) ->
            val isMath = ch == math
            val cs = if (!isMath && ch in 1..2) s?.channel(ch) else null
            if (cs?.enabled == false) return@mapNotNull null
            val vdiv = if (isMath) {
                p.measurements[ch]?.get(Measurement.VPP)?.let { org.openosc.core.scope.Ladders.nearest(kotlin.math.max(it / 6.0, 1e-3)) } ?: 1.0
            } else {
                cs?.scale ?: 1.0
            }
            LiveTrace(if (isMath) "MATH" else "CH$ch", colors[ch] ?: "#9E9E9E", t.t0, t.dt, t.samples(), vdiv, cs?.offset ?: 0.0)
        }
        val reading = _meter.value?.reading?.value?.takeIf { System.currentTimeMillis() - it.atMs < 3000 }
        val meterText = reading?.let { r -> (if (r.overload) "OL" else Units.format(r.value, r.function?.unit ?: "", 5)) + "  " + (r.function?.label ?: "") }
        val lines = p.measurements.toSortedMap().filterKeys { it in 1..2 }.map { (ch, m) ->
            "CH$ch  " + listOf(Measurement.FREQ, Measurement.VPP, Measurement.RMS, Measurement.MEAN, Measurement.DUTY)
                .joinToString("   ") { "${it.label} ${Units.format(m[it], it.unit, 4)}" }
        }
        val span = s?.let { ScopeEngine.screenSpan(it) }
        return LiveSnapshot("OpenOSC live · ${info?.model?.ifEmpty { null } ?: "scope"}", traces, s?.timeScale, span?.first, meterText, lines)
    }

    // ------------------------------------------------------------------ guided test procedure

    fun setTestPlanText(text: String) {
        testPlanText.value = text
        prefs.edit().putString("testPlan", text).apply()
    }

    /** Starts the plan in [testPlanText]; returns the lines it could not read. */
    fun startTest(): List<String> {
        val parsed = TestPlanText.parse(testPlanText.value)
        if (parsed.plan.steps.isEmpty()) return parsed.errors.ifEmpty { listOf("The plan has no steps.") }
        val run = TestRun(parsed.plan)
        _testRun.value = TestRunView(run, 0)
        testJob?.cancel()
        testJob = viewModelScope.launch {
            _meter.flatMapLatest { it?.reading ?: flowOf(null) }.collect { r ->
                if (r != null && _testRun.value?.run === run) run.offerMeter(r.function, r.value, r.overload)?.let { onTestResult(run, it) }
            }
        }
        meterNeeded(false)
        announceStep(run)
        return parsed.errors
    }

    fun stopTest() {
        testJob?.cancel()
        testJob = null
        _testRun.value = null
        meterNeeded(false)
    }

    fun testAnswer(pass: Boolean) = testAction { it.answer(pass)?.let { r -> assistant.cue(r.pass) } }

    fun testSkip() = testAction { it.skip() }

    fun testBack() = testAction { it.back() }

    private fun testAction(action: (TestRun) -> Unit) {
        val v = _testRun.value ?: return
        action(v.run)
        _testRun.value = TestRunView(v.run, v.version + 1)
        announceStep(v.run)
    }

    private fun onTestResult(run: TestRun, r: StepResult) {
        assistant.cue(r.pass)
        val v = _testRun.value ?: return
        _testRun.value = TestRunView(run, v.version + 1)
        val s = run.plan.steps[r.index]
        val value = r.value?.let { Speech.number(it, s.unit) } ?: ""
        assistant.say((if (r.pass == true) "pass" else "fail") + " $value")
        // Let the verdict be heard before the next prompt.
        viewModelScope.launch {
            kotlinx.coroutines.delay(1200)
            if (_testRun.value?.run === run) announceStep(run)
        }
    }

    private fun announceStep(run: TestRun) {
        val s = run.current
        if (s == null) {
            assistant.say("Test finished. ${run.passed} passed, ${run.failed} failed")
            meterNeeded(false)
            return
        }
        if (s.kind == StepKind.METER && s.function != null && _meter.value?.reading?.value?.function != s.function) {
            _meter.value?.select(s.function!!)
        }
        assistant.say("Step ${run.index + 1}. ${s.name}")
    }

    private val testNeedsMeter: Boolean
        get() = _testRun.value?.run?.let { r -> !r.done && r.plan.steps.drop(r.index).any { it.kind == StepKind.METER } } == true

    /** What a long-running measurement is doing, for the foreground notification; null when none runs. */
    private fun longMeasurementStatus(): String? {
        if (connection.value !is Connection.Connected) return null
        _testRun.value?.run?.takeIf { !it.done }?.let { r -> return "Test procedure: step ${r.index + 1} of ${r.plan.steps.size} · ${r.current?.name}" }
        if (liveServer?.running == true) return "Live view shared to a browser"
        val sweep = _phoneSweep.value?.state?.value
        if (sweep?.running == true) {
            return "Sweep: point ${sweep.step} of ${sweep.total}" + (sweep.currentHz?.let { " at ${Units.format(it, "Hz", 3)}" } ?: "")
        }
        val value = assistant.view.value.takeIf { it.reading != null }?.text(4)
        if (assistant.dischargeRunning) {
            val d = assistant.dischargeState.value
            return "Battery test: " + listOfNotNull(
                d?.volts?.let { Units.format(it, "V", 4) },
                d?.mAh?.let { "%.0f mAh".format(it) },
                d?.elapsedS?.let { "%d:%02d".format((it / 60).toInt(), (it % 60).toInt()) },
            ).joinToString(" · ")
        }
        if (assistant.eventsRunning) return "Counting events: ${assistant.events.value?.count ?: 0} · ${value ?: "--"}"
        if (assistant.options.value.logging) return "Logging the meter: ${value ?: "--"} · ${assistant.log.value.size} readings"
        return null
    }

    /** Whether leaving the app should open the floating window. */
    fun floatOnLeave(): Boolean = autoFloat.value && connection.value is Connection.Connected

    /** Keeps the DMM polling while something needs it (meter screen, overlay or a running log). */
    fun meterNeeded(screenVisible: Boolean) {
        val m = _meter.value ?: return
        val floating = pip.value && pipContent.value == PipContent.METER
        // SYST:PAR ON powers the DMM up next to the running scope. On a ZT703S fed by a phone
        // this restarted the meter, so it needs an explicit yes (and never in safe connection).
        if (safeLink || (!meterParallel.value && !demoLink)) {
            m.stop()
            return
        }
        if (screenVisible || floating || view.value.meterOverlay || assistant.options.value.logging || assistant.dischargeRunning || assistant.eventsRunning || testNeedsMeter) m.start() else m.stop()
    }

    private val usbEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            @Suppress("DEPRECATION")
            val d = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (d != null && !UsbCdcTransport.isOpenOsc(d)) return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> onUsbDetached()
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> onUsbAttached()
            }
        }
    }

    init {
        val filter = android.content.IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        androidx.core.content.ContextCompat.registerReceiver(app, usbEvents, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onCleared() {
        try {
            getApplication<Application>().unregisterReceiver(usbEvents)
        } catch (_: Exception) {
        }
        assistant.release()
        disconnect()
        super.onCleared()
    }

    companion object {
        const val HISTORY_FRAMES = 100
        const val HUNT_FINDINGS = 30
    }
}
