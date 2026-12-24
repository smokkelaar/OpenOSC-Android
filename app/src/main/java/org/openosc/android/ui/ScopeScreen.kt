@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openosc.android.AppViewModel
import org.openosc.android.LevelUnit
import org.openosc.android.Connection
import org.openosc.android.CursorMode
import org.openosc.android.ViewOptions
import org.openosc.android.measured
import org.openosc.android.quantity
import org.openosc.android.TrendTarget
import org.openosc.core.analysis.DecoderConfig
import org.openosc.core.analysis.MATH_CHANNEL
import org.openosc.core.analysis.PowerConfig
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.dsp.FftWindow
import org.openosc.core.dsp.MathOperation
import org.openosc.core.dsp.Measurement
import org.openosc.core.model.FrameKind
import org.openosc.core.model.ScopeSettings
import org.openosc.core.model.ScopeStatus
import org.openosc.core.model.Sweep
import org.openosc.core.scope.Ladders
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scope.Units
import kotlin.math.max

private enum class ScopePanel { CH1, CH2, TRIG, MATH, FFT, DECODE, CURSOR, MEAS, SEARCH, TIMING, CHECK, EYE, POWER, CAPTURE, DISPLAY }

@Composable
fun ScopeScreen(vm: AppViewModel) {
    val engine by vm.engine.collectAsState()
    val e = engine ?: return
    val settings by e.settings.collectAsState()
    val status by e.status.collectAsState()
    val stats by e.stats.collectAsState()
    val overview by e.overview.collectAsState()
    val live by vm.processed.collectAsState()
    val frozen by vm.frozen.collectAsState()
    val historyIndex by vm.historyIndex.collectAsState()
    val historySize by vm.historySize.collectAsState()
    val maskStats by vm.maskStats.collectAsState()
    val maskOn by vm.mask.collectAsState()
    val huntOn by vm.hunt.collectAsState()
    val processed = frozen ?: live
    val view by vm.view.collectAsState()
    val processing by vm.processing.collectAsState()
    val localWindow by vm.localWindow.collectAsState()
    val searchMarks by vm.searchMarks.collectAsState()
    val reference by vm.reference.collectAsState()
    val meter by vm.meter.collectAsState()
    val meterView by vm.assistant.view.collectAsState()
    var panel by remember { mutableStateOf<ScopePanel?>(null) }
    var logAxis by remember { mutableStateOf(true) }
    // The waterfall keeps the spectra of live frames (not of history or a frozen frame).
    var waterfallOn by rememberSaveable { mutableStateOf(false) }
    val waterfall = remember { org.openosc.core.analysis.Waterfall() }
    var waterfallVersion by remember { mutableStateOf(0L) }
    LaunchedEffect(live?.spectrum, waterfallOn, logAxis) {
        val sp = live?.spectrum
        if (waterfallOn && sp != null && frozen == null) {
            waterfall.add(sp, logAxis)
            waterfallVersion = waterfall.version
        }
    }
    val zoomAcc = remember { floatArrayOf(1f) }
    val plotLayer = rememberGraphicsLayer()
    val uiScope = rememberCoroutineScope()
    var snapNote by remember { mutableStateOf<String?>(null) }
    val savePng = rememberSaveFile("image/png") { snapNote = it }
    val context = androidx.compose.ui.platform.LocalContext.current
    fun snapshot(share: Boolean) {
        uiScope.launch {
            try {
                val plot = plotLayer.toImageBitmap().asAndroidBitmap()
                val stampText = java.text.DateFormat.getDateTimeInstance().format(java.util.Date())
                val check = vm.lastCheck.value
                val shown = vm.frozen.value ?: vm.processed.value
                val lines = org.openosc.core.analysis.Report.lines(shown, settings, view.measurements, stampText, e.info.value?.model) +
                    // A guided check's verdict documents the picture too (a repair record).
                    (check?.let { (title, r) -> listOf("$title: ${r.summary}") + r.lines.map { "  ${it.label}  ${it.value}" } } ?: emptyList())
                val out = java.io.ByteArrayOutputStream()
                withContext(Dispatchers.Default) {
                    ReportImage.withFooter(plot, lines).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
                val name = "openosc-scope-${stamp()}.png"
                if (share) {
                    shareBytes(context, name, "image/png", out.toByteArray())?.let { snapNote = "Share failed: $it" }
                } else {
                    savePng(name, out.toByteArray())
                }
            } catch (e: Exception) {
                snapNote = "Picture failed: ${e.message}"
            }
        }
    }

    LaunchedEffect(view.meterOverlay, meter) {
        if (view.meterOverlay && meter != null) vm.meterNeeded(false)
    }

    val s = settings
    val st = status
    val stopped = st?.stopped == true
    val source = processed?.source
    val rolling = source?.kind == FrameKind.VIEW
    val screen = s?.let { ScopeEngine.screenSpan(it) } ?: (-5e-3 to 5e-3)
    val window: Pair<Double, Double> = when {
        rolling && source != null && s != null -> {
            val end = source.traces.maxOf { it.tEnd }
            (end - 10 * s.timeScale) to end
        }
        stopped && localWindow != null -> localWindow!!
        else -> screen
    }
    LaunchedEffect(stopped) { if (!stopped) vm.localWindow.value = null }

    val mathAuto = processed?.measurements?.get(MATH_CHANNEL)?.get(Measurement.VPP)?.let { vpp ->
        Ladders.nearest(max(vpp / 6.0, 1e-3))
    } ?: 1.0

    // The plot's gesture loops outlive many recompositions and may keep the first onGesture they
    // got, so it reads these from state: after STOP a drag has to pan the record, not the trigger.
    val stoppedNow by rememberUpdatedState(stopped)
    val windowNow by rememberUpdatedState(window)
    val mathAutoNow by rememberUpdatedState(mathAuto)

    fun onGesture(g: PlotGesture) {
        val window = windowNow
        val cur = vm.engine.value?.settings?.value ?: return
        val span = window.second - window.first
        when (g) {
            is PlotGesture.Pan -> if (stoppedNow) {
                val d = -g.dxFrac * span
                vm.localWindow.value = (window.first + d) to (window.second + d)
            } else {
                e.setTriggerPosition(cur.triggerPosition + g.dxFrac * 100.0)
            }
            is PlotGesture.Zoom -> if (stoppedNow) {
                val minSpan = 1e-9
                val newSpan = (span / g.factor).coerceAtLeast(minSpan)
                val anchor = window.first + g.centerFrac * span
                val l = anchor - g.centerFrac * newSpan
                vm.localWindow.value = l to (l + newSpan)
            } else {
                zoomAcc[0] *= g.factor
                if (zoomAcc[0] > 1.35f) {
                    e.stepTimeScale(-1)
                    zoomAcc[0] = 1f
                } else if (zoomAcc[0] < 0.74f) {
                    e.stepTimeScale(+1)
                    zoomAcc[0] = 1f
                }
            }
            is PlotGesture.Offset -> {
                val ch = view.selectedChannel
                if (ch == MATH_CHANNEL) {
                    val sc = if (view.mathScale > 0) view.mathScale else mathAutoNow
                    vm.updateView { it.copy(mathOffset = it.mathOffset + g.dyDiv * sc) }
                } else {
                    val c = cur.channel(ch)
                    e.setChannelOffset(ch, c.offset + g.dyDiv * c.scale)
                }
            }
            is PlotGesture.Level -> {
                val c = cur.channel(cur.triggerSource)
                e.setTriggerLevel((cur.triggerLevel ?: 0.0) + g.dyDiv * c.scale)
            }
            is PlotGesture.Cursor -> vm.updateView {
                when (g.which) {
                    0 -> it.copy(cursorT1 = g.frac)
                    1 -> it.copy(cursorT2 = g.frac)
                    2 -> it.copy(cursorV1 = g.frac)
                    else -> it.copy(cursorV2 = g.frac)
                }
            }
            is PlotGesture.Scale -> if (view.selectedChannel != MATH_CHANNEL) e.stepChannelScale(view.selectedChannel, g.dir)
            PlotGesture.DoubleTap -> if (stoppedNow) vm.localWindow.value = null else e.setTriggerPosition(50.0)
            PlotGesture.End -> zoomAcc[0] = 1f
        }
    }

    val win = LocalScreen.current
    val short = win.short && win.landscape
    val plotText = win.plotText

    @Composable
    fun Wave(waveModifier: Modifier, low: Boolean, values: Boolean) {
        Box(
            waveModifier.padding(4.dp).drawWithContent {
                plotLayer.record { this@drawWithContent.drawContent() }
                drawLayer(plotLayer)
            },
        ) {
            if (view.xy) XyView(processed, s, Modifier.fillMaxSize()) else WaveformView(
                processed = processed,
                settings = s,
                window = window,
                view = view,
                reference = reference,
                mathAutoScale = mathAuto,
                triggerState = st?.triggerState,
                onGesture = ::onGesture,
                modifier = Modifier.fillMaxSize().testTag("waveform"),
                marks = searchMarks.first,
                markSelected = searchMarks.second,
            )
            ChannelLegend(s, view, processing.math, mathAuto, window, low, Modifier.align(Alignment.TopEnd).padding(6.dp))
            Column(Modifier.align(Alignment.BottomStart).padding(start = 22.dp, bottom = if (processed?.decoded?.isNotEmpty() == true) 24.dp else 4.dp)) {
                if (view.showInsight && !low) processed?.insight?.let { ins ->
                    Text(
                        "${chName(ins.channel)}: ${ins.kind.label}" + (ins.details.firstOrNull()?.let { " · $it" } ?: ""),
                        color = Palette.textDim,
                        fontSize = 11.sp * plotText,
                    )
                }
                if (view.showMeasurements && values) MeasurementBar(processed, view, low)
            processed?.power?.let { pw ->
                Text(
                    "P ${Units.format(pw.real, "W", 4)}  S ${Units.format(pw.apparent, "VA", 4)}  PF ${"%.3f".format(pw.powerFactor)}",
                    color = Palette.warn,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp * plotText,
                )
            }
            }
            if (view.meterOverlay && meter != null && meterView.reading != null) {
                Text(
                    "DMM ${meterView.text(5)}" + (meterView.tag?.let { " $it" } ?: ""),
                    color = Palette.ok,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 16.sp * plotText,
                    modifier = Modifier.align(Alignment.TopStart).padding(start = 24.dp, top = 6.dp)
                        .background(Palette.background.copy(alpha = 0.7f), RoundedCornerShape(6.dp)).padding(4.dp),
                )
            }
        }
    }

    @Composable
    fun Spectra(spectrumModifier: Modifier, waterfallModifier: Modifier) {
        SpectrumView(
            spectrum = processed?.spectrum,
            harmonics = processed?.harmonics,
            channel = processing.fftChannel,
            logAxis = logAxis,
            modifier = spectrumModifier.padding(horizontal = 4.dp),
        )
        if (waterfallOn) {
            WaterfallView(waterfall, waterfallVersion, modifier = waterfallModifier.padding(horizontal = 4.dp).testTag("waterfall"))
        }
    }

    @Composable
    fun PlotArea(m: Modifier, tight: Boolean) {
        Column(m) {
            if (!tight) StatusBar(s, st, stats.framesPerSecond, rolling, stopped && localWindow != null, processed?.etsCoverage)
            if (historyIndex != null || (maskOn.enabled && maskStats.tested > 0)) {
                Row(Modifier.fillMaxWidth().background(Palette.surfaceHigh).padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    historyIndex?.let { i ->
                        Tag("HISTORY ${i + 1}/$historySize", Palette.warn)
                        Spacer(Modifier.width(6.dp))
                        Text("Live", color = Palette.accent, fontSize = 12.sp, modifier = Modifier.clickable { vm.showHistory(null) }.padding(4.dp))
                        Spacer(Modifier.width(10.dp))
                    }
                    if (maskOn.enabled && maskStats.tested > 0) {
                        Tag("MASK ${maskStats.failed} fail / ${maskStats.tested}", if (maskStats.failed > 0) Palette.bad else Palette.ok)
                    }
                }
            }
            if (view.showOverview && !tight && overview != null) {
                OverviewStrip(
                    overview = overview,
                    window = window,
                    onSeek = { t ->
                        val span = window.second - window.first
                        if (stopped) vm.localWindow.value = (t - span / 2) to (t + span / 2)
                    },
                    modifier = Modifier.fillMaxWidth().height(26.dp).padding(horizontal = 4.dp),
                )
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val fftOn = processing.fftChannel != 0
                // With an open panel or on a phone on its side little height is left: then the
                // spectrum goes beside the trace and the labels over it are kept short.
                val low = maxHeight < 330.dp && (short || maxWidth >= 480.dp) || maxHeight < 230.dp
                if (low && fftOn) {
                    Row(Modifier.fillMaxSize()) {
                        Wave(Modifier.weight(1f).fillMaxHeight(), low = true, values = this@BoxWithConstraints.maxWidth >= 760.dp)
                        Column(Modifier.weight(1f).fillMaxHeight().padding(vertical = 4.dp)) {
                            Spectra(Modifier.weight(1f).fillMaxWidth(), Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                } else {
                    // The trace always keeps the larger part.
                    val share = maxHeight * (if (waterfallOn) 0.28f else 0.42f)
                    val spectrumHeight = minOf(share, if (win.large) (win.height * 0.25f).coerceIn(150.dp, 320.dp) else 150.dp)
                    val waterfallHeight = minOf(share, if (win.large) (win.height * 0.2f).coerceIn(130.dp, 280.dp) else 130.dp)
                    // On a narrow window the values wrap over more lines, which would cover a low trace.
                    val narrow = maxWidth < 480.dp
                    val brief = low || (fftOn && narrow && maxHeight < 440.dp)
                    val values = !tight && !(narrow && maxHeight < 150.dp)
                    Column(Modifier.fillMaxSize()) {
                        Wave(Modifier.weight(1f).fillMaxWidth(), brief, values)
                        if (fftOn) Spectra(Modifier.fillMaxWidth().height(spectrumHeight), Modifier.fillMaxWidth().height(waterfallHeight))
                    }
                }
            }
        }
    }

    @Composable
    fun Panels(panelModifier: Modifier) {
        panel?.let { p ->
            Box(panelModifier.padding(horizontal = 6.dp, vertical = 2.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    when (p) {
                        ScopePanel.CH1 -> ChannelPanel(vm, 1, s) { panel = null }
                        ScopePanel.CH2 -> ChannelPanel(vm, 2, s) { panel = null }
                        ScopePanel.TRIG -> TriggerPanel(vm, s, st, processed) { panel = null }
                        ScopePanel.MATH -> MathPanel(vm, mathAuto) { panel = null }
                        ScopePanel.FFT -> FftPanel(vm, logAxis, { logAxis = it }, waterfallOn, { on ->
                            waterfallOn = on
                            waterfall.clear()
                            waterfallVersion = waterfall.version
                        }) { panel = null }
                        ScopePanel.DECODE -> DecodePanel(vm, processed) { panel = null }
                        ScopePanel.CURSOR -> CursorPanel(vm) { panel = null }
                        ScopePanel.MEAS -> MeasurePanel(vm, processed) { panel = null }
                        ScopePanel.SEARCH -> SearchPanel(vm, processed, stopped, window) { panel = null }
                        ScopePanel.TIMING -> TimingPanel(vm, processed, stopped) { panel = null }
                        ScopePanel.CHECK -> ChecksPanel(vm, processed) { panel = null }
                        ScopePanel.EYE -> EyePanel(vm, processed) { panel = null }
                        ScopePanel.POWER -> PowerPanel(vm, processed) { panel = null }
                        ScopePanel.CAPTURE -> CapturePanel(vm) { panel = null }
                        ScopePanel.DISPLAY -> DisplayPanel(vm) { panel = null }
                    }
                }
            }
        }
    }

    /** The buttons that open the panels; wrapped where there is room for all of them, else one row that scrolls. */
    @Composable
    fun PanelChips(wrap: Boolean, modifier: Modifier = Modifier) {
        @Composable
        fun chips() {
            fun toggle(p: ScopePanel) {
                panel = if (panel == p) null else p
            }
            val c1 = s?.channel(1)
            val c2 = s?.channel(2)
            Choice("CH1 ${c1?.let { view.quantity(1, it.scale, 2) } ?: ""}", panel == ScopePanel.CH1, Palette.ch1) { toggle(ScopePanel.CH1) }
            Choice("CH2 ${c2?.let { view.quantity(2, it.scale, 2) } ?: ""}", panel == ScopePanel.CH2, Palette.ch2) { toggle(ScopePanel.CH2) }
            Choice("Trig ${s?.let { "CH${it.triggerSource} ${if (it.triggerRising) "↑" else "↓"}" } ?: ""}", panel == ScopePanel.TRIG, Palette.trigger) { toggle(ScopePanel.TRIG) }
            Choice("Math", panel == ScopePanel.MATH || processing.math != null, Palette.math) { toggle(ScopePanel.MATH) }
            Choice("FFT", panel == ScopePanel.FFT || processing.fftChannel != 0) { toggle(ScopePanel.FFT) }
            Choice("Decode", panel == ScopePanel.DECODE || processing.decoder != null, Palette.ok) { toggle(ScopePanel.DECODE) }
            Choice("Cursors", panel == ScopePanel.CURSOR || view.cursors != CursorMode.OFF, Palette.cursor) { toggle(ScopePanel.CURSOR) }
            Choice("Measure", panel == ScopePanel.MEAS) { toggle(ScopePanel.MEAS) }
            Choice("Search", panel == ScopePanel.SEARCH) { toggle(ScopePanel.SEARCH) }
            Choice("Jitter", panel == ScopePanel.TIMING) { toggle(ScopePanel.TIMING) }
            Choice("Checks", panel == ScopePanel.CHECK, Palette.ok) { toggle(ScopePanel.CHECK) }
            Choice("Eye", panel == ScopePanel.EYE) { toggle(ScopePanel.EYE) }
            Choice("Power", panel == ScopePanel.POWER || processing.power != null, Palette.warn) { toggle(ScopePanel.POWER) }
            Choice("History & hunt", panel == ScopePanel.CAPTURE || historyIndex != null || maskOn.enabled || huntOn.enabled, Palette.cursor) { toggle(ScopePanel.CAPTURE) }
            Choice("Display", panel == ScopePanel.DISPLAY) { toggle(ScopePanel.DISPLAY) }
        }
        if (wrap) {
            FlowRow(modifier.padding(horizontal = 6.dp, vertical = 2.dp)) { chips() }
        } else {
            Row(modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 2.dp)) { chips() }
        }
    }

    @Composable
    fun SnapNote() {
        snapNote?.let { Text(it, color = Palette.textDim, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp)) }
    }

    // Both keep their state (scroll position, typed text, afterglow) when the window turns or folds.
    val plot = rememberMovable {
        // In a small split-screen window with a panel open, the trace gets what little height is left.
        BoxWithConstraints(Modifier.fillMaxSize()) { PlotArea(Modifier.fillMaxSize(), tight = maxHeight < 170.dp) }
    }
    val panels = rememberMovable { Panels(Modifier.fillMaxWidth()) }

    BoxWithConstraints(Modifier.fillMaxSize().background(Palette.background)) {
        val high = maxHeight
        val wide = maxWidth
        when {
            // A phone on its side: the whole width for the trace, one row of controls under it,
            // and a panel beside it only while it is open.
            short && wide >= 600.dp -> Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f)) {
                    val open = panel != null
                    if (open && view.controlsLeft) Box(Modifier.width(330.dp).fillMaxHeight()) { panels() }
                    Box(Modifier.weight(1f).fillMaxHeight()) { plot() }
                    if (open && !view.controlsLeft) Box(Modifier.width(330.dp).fillMaxHeight()) { panels() }
                }
                SnapNote()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TransportRow(vm, s, st, stopped, Modifier, onSnapshot = ::snapshot)
                    PanelChips(wrap = false, Modifier.weight(1f))
                }
            }
            // A tablet: a front panel beside the plot, with the main controls always in reach.
            wide > high && wide >= 600.dp -> {
                val dock = (wide * 0.3f).coerceIn(320.dp, 420.dp)
                // A desktop-sized window: an open panel gets a column of its own and the knobs stay.
                val roomForBoth = wide >= 1400.dp
                val extra = @Composable {
                    if (roomForBoth && panel != null) Box(Modifier.width(400.dp).fillMaxHeight()) { panels() }
                }
                val controls = @Composable {
                    Column(Modifier.width(dock).fillMaxHeight()) {
                        TransportRow(vm, s, st, stopped, Modifier.fillMaxWidth(), timeBase = false, onSnapshot = ::snapshot)
                        SnapNote()
                        Box(Modifier.padding(horizontal = 12.dp)) { TimeBaseStep(e, s) }
                        Box(Modifier.weight(1f)) {
                            if (panel != null && !roomForBoth) panels() else QuickControls(vm, s, processed, stacked = true, Modifier.verticalScroll(rememberScrollState()))
                        }
                        PanelChips(wrap = high >= 640.dp, Modifier.fillMaxWidth())
                    }
                }
                Row(Modifier.fillMaxSize()) {
                    if (view.controlsLeft) {
                        controls()
                        extra()
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) { plot() }
                    if (!view.controlsLeft) {
                        extra()
                        controls()
                    }
                }
            }
            else -> Column(Modifier.fillMaxSize()) {
                val roomy = wide >= 600.dp && high >= 700.dp
                Box(Modifier.weight(1f).fillMaxWidth()) { plot() }
                if (panel != null) {
                    Box(Modifier.fillMaxWidth().heightIn(max = if (roomy) high * 0.42f else minOf(300.dp, high * 0.5f))) { panels() }
                } else if (roomy) {
                    QuickControls(vm, s, processed, stacked = false)
                }
                TransportRow(vm, s, st, stopped, Modifier.fillMaxWidth(), onSnapshot = ::snapshot)
                SnapNote()
                PanelChips(wrap = roomy && (panel == null || high >= 1000.dp), Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * The knobs of a bench scope: V/div and position of both channels and the trigger, in reach
 * without opening a panel. [stacked]: the trigger under the channels, for a narrow column.
 */
@Composable
private fun QuickControls(vm: AppViewModel, s: ScopeSettings?, p: ProcessedFrame?, stacked: Boolean, modifier: Modifier = Modifier) {
    val e = vm.engine.value ?: return
    val set = s ?: return
    val view by vm.view.collectAsState()
    val gap = Arrangement.spacedBy(6.dp)

    @Composable
    fun ChannelCard(ch: Int, m: Modifier) {
        val c = set.channel(ch)
        val color = Palette.channel(ch)
        QuickCard("CH$ch", color, m.testTag("quick-ch$ch"), action = {
            Switch(checked = c.enabled, onCheckedChange = { e.setChannelEnabled(ch, it) }, modifier = Modifier.semantics { contentDescription = "Channel $ch on" })
        }) {
            QuickStep((view.sensors[ch]?.unit ?: "V") + "/div", view.quantity(ch, c.scale), color, { e.stepChannelScale(ch, -1) }, { e.stepChannelScale(ch, +1) })
            QuickStep("Position", view.quantity(ch, c.offset), color, { e.setChannelOffset(ch, c.offset - c.scale / 5) }, { e.setChannelOffset(ch, c.offset + c.scale / 5) }, repeat = true)
        }
    }

    @Composable
    fun TriggerCard(m: Modifier) {
        val src = set.triggerSource
        val scale = set.channel(src).scale
        QuickCard("Trigger", Palette.trigger, m.testTag("quick-trigger"), action = {
            // One tap turns these over; every other trigger setting is in the Trig panel.
            CompactButton("CH$src", Palette.channel(src), filled = false) { e.setTriggerSource(3 - src) }
            Spacer(Modifier.width(6.dp))
            CompactButton(
                if (set.triggerRising) " ↑ " else " ↓ ", Palette.trigger, filled = false,
                label = if (set.triggerRising) "Rising edge" else "Falling edge",
            ) {
                if (set.triggerMode.startsWith("EDGE", ignoreCase = true)) e.setTriggerSlope(!set.triggerRising) else e.setTriggerPolarity(!set.triggerRising)
            }
        }) {
            QuickStep("Level", Units.format(set.triggerLevel, "V"), Palette.trigger, { e.setTriggerLevel((set.triggerLevel ?: 0.0) - scale / 5) }, { e.setTriggerLevel((set.triggerLevel ?: 0.0) + scale / 5) }, repeat = true)
            Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                CompactButton("Level 50%", Palette.text, filled = false) {
                    val m1 = p?.measurements?.get(src)
                    val top = m1?.get(Measurement.TOP)
                    val base = m1?.get(Measurement.BASE)
                    if (top != null && base != null) e.setTriggerLevel((top + base) / 2)
                }
                CompactButton("FORCE", Palette.text, filled = false) { e.forceTrigger() }
            }
        }
    }

    if (stacked) {
        Column(modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = gap) {
            Row(horizontalArrangement = gap) { for (ch in 1..2) ChannelCard(ch, Modifier.weight(1f)) }
            TriggerCard(Modifier.fillMaxWidth())
            GeneratorCard(vm)
        }
    } else {
        Row(modifier.padding(horizontal = 6.dp, vertical = 2.dp), horizontalArrangement = gap) {
            for (ch in 1..2) ChannelCard(ch, Modifier.weight(1f))
            TriggerCard(Modifier.weight(1f))
        }
    }
}

@Composable
private fun TimeBaseStep(e: ScopeEngine, s: ScopeSettings?) {
    QuickStep("Time/div", s?.let { Units.format(it.timeScale, "s", 3) } ?: "--", Palette.text, { e.stepTimeScale(+1) }, { e.stepTimeScale(-1) }, "Slower time base", "Faster time base")
}

/** The generator next to the scope: its frequency and output, without leaving the trace. */
@Composable
private fun GeneratorCard(vm: AppViewModel) {
    val g = vm.generator.collectAsState().value ?: return
    val st by g.state.collectAsState()
    LaunchedEffect(g) { g.refresh() }
    QuickCard("Generator", Palette.accent, Modifier.fillMaxWidth().testTag("quick-generator"), action = {
        Text(st.shape.label, color = Palette.textDim, fontSize = 13.sp, maxLines = 1)
        Spacer(Modifier.width(8.dp))
        Switch(checked = st.output, onCheckedChange = { g.setOutput(it) }, modifier = Modifier.semantics { contentDescription = "Generator output on" })
    }) {
        QuickStep("Frequency", Units.format(st.frequency, "Hz", 4), Palette.accent, { g.setFrequency(Units.step125(st.frequency, -1).coerceAtLeast(0.1)) }, { g.setFrequency(Units.step125(st.frequency, +1)) })
    }
}

@Composable
private fun QuickCard(title: String, color: Color, modifier: Modifier, action: @Composable () -> Unit, content: @Composable () -> Unit) {
    Column(modifier.background(Palette.surface, RoundedCornerShape(12.dp)).padding(horizontal = 6.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth().height(44.dp).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = color, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, modifier = Modifier.weight(1f))
            action()
        }
        content()
    }
}

/** A value between two buttons, narrow enough for two next to each other in the front panel. */
@Composable
private fun QuickStep(label: String, value: String, color: Color, onMinus: () -> Unit, onPlus: () -> Unit, minusLabel: String = "$label down", plusLabel: String = "$label up", repeat: Boolean = false) {
    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        CompactButton(" − ", Palette.text, filled = false, label = minusLabel, repeat = repeat, onClick = onMinus)
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = Palette.textDim, fontSize = 11.sp, lineHeight = 13.sp, maxLines = 1)
            Text(value, color = color, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 17.sp, maxLines = 1, softWrap = false)
        }
        CompactButton(" + ", Palette.text, filled = false, label = plusLabel, repeat = repeat, onClick = onPlus)
    }
}

@Composable
private fun StatusBar(s: ScopeSettings?, st: ScopeStatus?, fps: Double, rolling: Boolean, localZoom: Boolean, etsCoverage: Double? = null) {
    Row(
        Modifier.fillMaxWidth().background(Palette.surface).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val state = if (rolling) "ROLL" else st?.triggerState ?: "--"
        val color = when (state) {
            "TD", "RUN", "ROLL" -> Palette.ok
            "AUTO" -> Palette.accent
            "WAIT" -> Palette.warn
            "STOP" -> Palette.bad
            else -> Palette.textDim
        }
        Tag(state, color)
        Spacer(Modifier.width(8.dp))
        st?.sweep?.let { Tag(it.name, Palette.textDim) }
        Spacer(Modifier.width(8.dp))
        Text(Units.format(st?.sampleRate, "Sa/s"), color = Palette.textDim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.width(8.dp))
        s?.let {
            val counter = st?.counterHz?.getOrNull(it.triggerSource - 1)
            if (counter != null) Text("f ${Units.format(counter, "Hz", 5)}", color = Palette.channel(it.triggerSource), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
        Spacer(Modifier.weight(1f))
        if (localZoom) Tag("ZOOM", Palette.accent)
        etsCoverage?.let {
            Spacer(Modifier.width(6.dp))
            Tag("ETS ${(it * 100).toInt()}%", if (it >= 0.6) Palette.ok else Palette.warn)
        }
        Spacer(Modifier.width(6.dp))
        Text("%.0f fps".format(fps), color = Palette.textDim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun ChannelLegend(s: ScopeSettings?, view: org.openosc.android.ViewOptions, math: MathOperation?, mathAuto: Double, window: Pair<Double, Double>, oneLine: Boolean, modifier: Modifier) {
    val size = 12.sp * LocalScreen.current.plotText

    @Composable
    fun entries() {
        val span = window.second - window.first
        Text("${Units.format(span / 10, "s")}/div", color = Palette.text, fontSize = size, fontFamily = FontFamily.Monospace)
        if (s != null) for (ch in 1..2) {
            val c = s.channel(ch)
            if (!c.enabled) continue
            Text(
                "CH$ch ${view.quantity(ch, c.scale)}/div ${if (c.acCoupled) "AC" else "DC"}" + if (c.probe != 1.0) " ×${c.probe.toInt()}" else "",
                color = Palette.channel(ch),
                fontSize = size,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (math != null) {
            val sc = if (view.mathScale > 0) view.mathScale else mathAuto
            Text("M ${math.label} ${Units.format(sc, "")}/div", color = Palette.math, fontSize = size, fontFamily = FontFamily.Monospace)
        }
    }
    val box = modifier.background(Palette.background.copy(alpha = 0.6f), RoundedCornerShape(6.dp)).padding(horizontal = 4.dp, vertical = if (oneLine) 0.dp else 4.dp)
    if (oneLine) FlowRow(box, horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) { entries() }
    else Column(box, horizontalAlignment = Alignment.End) { entries() }
}

@Composable
private fun MeasurementBar(p: ProcessedFrame?, view: ViewOptions, short: Boolean) {
    if (p == null) return
    val size = 12.sp * LocalScreen.current.plotText
    Column(Modifier.background(Palette.background.copy(alpha = 0.65f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = if (short) 0.dp else 3.dp)) {
        for ((ch, m) in p.measurements.toSortedMap()) {
            // One unbreakable item per value, so a line never splits a number from its unit.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(chName(ch), color = Palette.channel(ch), fontSize = size, fontFamily = FontFamily.Monospace, softWrap = false)
                for (k in view.measurements) {
                    Text("${k.label} ${view.measured(ch, k, m[k])}", color = Palette.channel(ch), fontSize = size, fontFamily = FontFamily.Monospace, softWrap = false, maxLines = 1)
                }
            }
        }
        if (!short) p.delay?.let { (d, ph) ->
            if (d != null) Text("CH1→CH2 delay ${Units.format(d, "s")}" + (ph?.let { "  phase %.1f°".format(it) } ?: ""), color = Palette.textDim, fontSize = size, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun TransportRow(vm: AppViewModel, s: ScopeSettings?, st: ScopeStatus?, stopped: Boolean, modifier: Modifier, timeBase: Boolean = true, onSnapshot: (Boolean) -> Unit) {
    val e = vm.engine.value ?: return
    // Closer together on a narrow phone (360 dp), so that everything stays on one line there.
    val narrow = LocalScreen.current.width < 390.dp
    val pad = if (narrow) 7.dp else 9.dp
    val gap = if (narrow) 4.dp else 5.dp
    // Two groups, so that a narrow column puts the time base on a line of its own instead of
    // squeezing its last button away.
    FlowRow(
        modifier.padding(horizontal = 6.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.padding(end = gap), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
            CompactButton(if (stopped) "RUN" else "STOP", if (stopped) Palette.ok else Palette.bad, padding = pad) { if (stopped) e.run() else e.stopAcquisition() }
            CompactButton("SINGLE", if (st?.sweep == Sweep.SINGLE) Palette.warn else Palette.accent, padding = pad) { e.single() }
            val autoRunning by e.autoSetupRunning.collectAsState()
            CompactButton(if (autoRunning) "AUTO…" else "AUTO", if (autoRunning) Palette.warn else Palette.accent, padding = pad) { if (!autoRunning) e.autoSetup() }
            Box {
                var menu by remember { mutableStateOf(false) }
                CompactButton("PNG", Palette.text, filled = false, padding = pad) { menu = true }
                androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Save picture") }, onClick = { menu = false; onSnapshot(false) })
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Share picture") }, onClick = { menu = false; onSnapshot(true) })
                }
            }
        }
        if (timeBase) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
            CompactButton(" − ", Palette.text, filled = false, label = "Slower time base", padding = pad) { e.stepTimeScale(+1) }
            Text(
                s?.let { Units.format(it.timeScale, "s", 3) } ?: "--",
                fontFamily = FontFamily.Monospace,
                color = Palette.text,
                fontSize = 14.sp,
                maxLines = 1,
                softWrap = false,
            )
            CompactButton(" + ", Palette.text, filled = false, label = "Faster time base", padding = pad) { e.stepTimeScale(-1) }
        }
    }
}

@Composable
private fun ChannelPanel(vm: AppViewModel, ch: Int, s: ScopeSettings?, onClose: () -> Unit) {
    val e = vm.engine.value ?: return
    val c = s?.channel(ch) ?: return
    val view by vm.view.collectAsState()
    val color = Palette.channel(ch)
    Panel("Channel $ch", onClose) {
        SwitchRow("Enabled", c.enabled) { e.setChannelEnabled(ch, it) }
        Stepper((view.sensors[ch]?.unit ?: "V") + "/div", view.quantity(ch, c.scale), color, { e.stepChannelScale(ch, -1) }, { e.stepChannelScale(ch, +1) })
        Stepper("Offset", view.quantity(ch, c.offset), color, { e.setChannelOffset(ch, c.offset - c.scale / 5) }, { e.setChannelOffset(ch, c.offset + c.scale / 5) }) {
            SmallButton("0") { e.setChannelOffset(ch, 0.0) }
        }
        ChoiceRow("Coupling", listOf(false, true), c.acCoupled, { if (it) "AC" else "DC" }, color) { e.setCoupling(ch, it) }
        ChoiceRow("Probe", listOf(1.0, 10.0, 100.0), c.probe, { "×${it.toInt()}" }, color) { e.setProbe(ch, it) }
        SensorSettings(vm, ch, view.sensors[ch], color)
        ChannelFilterSettings(vm, ch, color)
        SwitchRow("Drag at the left edge moves this channel", view.selectedChannel == ch) { if (it) vm.updateView { v -> v.copy(selectedChannel = ch) } }
    }
}

@Composable
private fun TriggerPanel(vm: AppViewModel, s: ScopeSettings?, st: ScopeStatus?, p: ProcessedFrame?, onClose: () -> Unit) {
    val e = vm.engine.value ?: return
    val set = s ?: return
    val src = set.triggerSource
    val scale = set.channel(src).scale
    val mode = set.triggerMode.uppercase()
    Panel("Trigger", onClose) {
        ChoiceRow("Type", TRIGGER_TYPES.keys.toList(), TRIGGER_TYPES.keys.firstOrNull { mode.startsWith(it) } ?: "EDGE", { TRIGGER_TYPES[it] ?: it }, Palette.trigger) { e.setTriggerMode(it) }
        ChoiceRow("Source", listOf(1, 2), src, { "CH$it" }, Palette.channel(src)) { e.setTriggerSource(it) }
        if (mode.startsWith("EDGE")) {
            ChoiceRow("Slope", listOf(true, false), set.triggerRising, { if (it) "Rising ↑" else "Falling ↓" }, Palette.trigger) { e.setTriggerSlope(it) }
        } else {
            ChoiceRow("Polarity", listOf(true, false), set.triggerRising, { if (it) "Positive" else "Negative" }, Palette.trigger) { e.setTriggerPolarity(it) }
        }
        if (mode.startsWith("PULS") || mode.startsWith("RUNT") || mode.startsWith("SLOP")) {
            val whens = if (mode.startsWith("RUNT")) listOf("ANY", "LESS", "GRE", "INS", "OUTS") else listOf("LESS", "GRE", "INS", "OUTS")
            val w = set.triggerWhen?.uppercase()?.let { cur -> whens.firstOrNull { cur.startsWith(it.take(3)) } } ?: whens.first()
            ChoiceRow(if (mode.startsWith("SLOP")) "Transition time" else "Width", whens, w, { WHEN_LABELS[it] ?: it }, Palette.trigger) { e.setTriggerWhen(it) }
            val low = set.triggerTimeLow ?: 1e-6
            val high = set.triggerTimeHigh ?: 1e-3
            if (w == "GRE" || w == "INS" || w == "OUTS") {
                Stepper("Lower limit", Units.format(low, "s"), Palette.trigger, { e.setTriggerTimeLow(Units.step125(low, -1).coerceAtLeast(1e-9)) }, { e.setTriggerTimeLow(Units.step125(low, +1).coerceAtMost(1.0)) })
            }
            if (w == "LESS" || w == "INS" || w == "OUTS") {
                Stepper("Upper limit", Units.format(high, "s"), Palette.trigger, { e.setTriggerTimeHigh(Units.step125(high, -1).coerceAtLeast(1e-9)) }, { e.setTriggerTimeHigh(Units.step125(high, +1).coerceAtMost(1.0)) })
            }
            if (mode.startsWith("PULS")) {
                p?.measurements?.get(src)?.let { m ->
                    val width = if (set.triggerRising) m[Measurement.POS_WIDTH] else m[Measurement.NEG_WIDTH]
                    if (width != null) Text("Current pulses on CH$src are about ${Units.format(width, "s")} wide.", color = Palette.textDim, fontSize = 12.sp)
                }
            }
        }
        if (mode.startsWith("RUNT") || mode.startsWith("SLOP")) {
            val lo = set.triggerLevelLow ?: 0.0
            val hi = set.triggerLevelHigh ?: scale
            Stepper("Low level", Units.format(lo, "V"), Palette.trigger, { e.setTriggerLevelLow(lo - scale / 5) }, { e.setTriggerLevelLow(lo + scale / 5) })
            Stepper("High level", Units.format(hi, "V"), Palette.trigger, { e.setTriggerLevelHigh(hi - scale / 5) }, { e.setTriggerLevelHigh(hi + scale / 5) }) {
                SmallButton("10/90") {
                    val m = p?.measurements?.get(src)
                    val top = m?.get(Measurement.TOP)
                    val base = m?.get(Measurement.BASE)
                    if (top != null && base != null) {
                        e.setTriggerLevelLow(base + 0.1 * (top - base))
                        e.setTriggerLevelHigh(base + 0.9 * (top - base))
                    }
                }
            }
        }
        if (mode.startsWith("VID")) VideoTrigger(e)
        ChoiceRow("Mode", Sweep.entries.toList(), st?.sweep ?: Sweep.AUTO, { it.name.lowercase().replaceFirstChar { c -> c.uppercase() } }, Palette.trigger) { e.setSweep(it) }
        Stepper("Level", Units.format(set.triggerLevel, "V"), Palette.trigger, {
            e.setTriggerLevel((set.triggerLevel ?: 0.0) - scale / 5)
        }, { e.setTriggerLevel((set.triggerLevel ?: 0.0) + scale / 5) }) {
            SmallButton("50%") {
                val m = p?.measurements?.get(src)
                val top = m?.get(Measurement.TOP)
                val base = m?.get(Measurement.BASE)
                if (top != null && base != null) e.setTriggerLevel((top + base) / 2)
            }
        }
        Stepper("Position", "%.1f %%".format(set.triggerPosition), Palette.trigger, { e.setTriggerPosition(set.triggerPosition - 10) }, { e.setTriggerPosition(set.triggerPosition + 10) }) {
            SmallButton("50") { e.setTriggerPosition(50.0) }
        }
        SwitchRow("Noise reject", set.noiseReject) { e.setNoiseReject(it) }
        SwitchRow("Roll at slow time bases", set.rollAllowed) { e.setRoll(it) }
        FlowRow { ActionButton("FORCE") { e.forceTrigger() } }
    }
}

@Composable
private fun MathPanel(vm: AppViewModel, mathAuto: Double, onClose: () -> Unit) {
    val processing by vm.processing.collectAsState()
    val view by vm.view.collectAsState()
    Panel("Math (computed on the phone)", onClose) {
        ChoiceRow(null, listOf<MathOperation?>(null) + MathOperation.entries, processing.math, { it?.label ?: "Off" }, Palette.math) { op ->
            vm.updateProcessing {
                // A notch starts on the mains; the other filters keep their corner.
                if (op == MathOperation.NOTCH && it.filterHz !in listOf(50.0, 60.0)) it.copy(math = op, filterHz = 50.0) else it.copy(math = op)
            }
        }
        if (processing.math?.isFilter == true) {
            val options = if (processing.math == MathOperation.NOTCH) {
                listOf(50.0, 60.0, 100.0, 120.0, 400.0)
            } else {
                listOf(10.0, 50.0, 100.0, 300.0, 1e3, 3e3, 10e3, 30e3, 100e3, 300e3, 1e6, 3e6)
            }
            ChoiceRow(
                if (processing.math == MathOperation.NOTCH) "Notch frequency" else "Corner frequency",
                options, processing.filterHz, { Units.format(it, "Hz", 2) }, Palette.math,
            ) { f -> vm.updateProcessing { it.copy(filterHz = f) } }
            Text(
                "Runs forward and backward over the record, so it shifts nothing in time. Above 45 % of the sample rate the trace passes unchanged.",
                color = Palette.textDim, fontSize = 12.sp,
            )
        }
        val sc = if (view.mathScale > 0) view.mathScale else mathAuto
        Stepper("Scale", Units.format(sc, "") + "/div" + if (view.mathScale <= 0) " auto" else "", Palette.math, {
            vm.updateView { it.copy(mathScale = Ladders.step(sc, -1, 1e-9, 1e9)) }
        }, { vm.updateView { it.copy(mathScale = Ladders.step(sc, +1, 1e-9, 1e9)) } }) {
            SmallButton("Auto") { vm.updateView { it.copy(mathScale = 0.0, mathOffset = 0.0) } }
        }
        SwitchRow("Drag at the left edge moves the math trace", view.selectedChannel == MATH_CHANNEL) {
            vm.updateView { v -> v.copy(selectedChannel = if (it) MATH_CHANNEL else 1) }
        }
        Text("CH1 × CH2 with a current probe or shunt on CH2 gives instantaneous power; its Mean is the real power.", color = Palette.textDim, fontSize = 12.sp)
    }
}

@Composable
private fun FftPanel(vm: AppViewModel, logAxis: Boolean, onLog: (Boolean) -> Unit, waterfall: Boolean, onWaterfall: (Boolean) -> Unit, onClose: () -> Unit) {
    val processing by vm.processing.collectAsState()
    Panel("Spectrum (FFT on the phone)", onClose) {
        ChoiceRow("Source", listOf(0, 1, 2, MATH_CHANNEL), processing.fftChannel, { if (it == 0) "Off" else chName(it) }) { ch ->
            vm.updateProcessing { it.copy(fftChannel = ch) }
        }
        ChoiceRow("Window", FftWindow.entries.toList(), processing.fftWindow, { it.label }) { w -> vm.updateProcessing { it.copy(fftWindow = w) } }
        SwitchRow("Logarithmic frequency axis", logAxis, onLog)
        SwitchRow("Waterfall: the spectrum over time", waterfall, onWaterfall)
        ChoiceRow("Average (in power)", listOf(1, 4, 16, 64), processing.fftAverage, { if (it == 1) "Off" else "$it" }) { n ->
            vm.updateProcessing { it.copy(fftAverage = n) }
        }
        SwitchRow("Max hold (grey): keeps the highest level of each frequency", processing.fftMaxHold) { on ->
            vm.updateProcessing { it.copy(fftMaxHold = on) }
        }
        Text("Uses every fetched sample (up to the resolution set under Display), not the meter's 2K-point FFT. Flat top gives the most accurate levels.", color = Palette.textDim, fontSize = 12.sp)
    }
}

@Composable
private fun DecodePanel(vm: AppViewModel, p: ProcessedFrame?, onClose: () -> Unit) {
    val processing by vm.processing.collectAsState()
    val cfg = processing.decoder
    Panel("Protocol decoder (on the phone)", onClose) {
        val kinds = listOf("Off", "UART", "I²C", "SPI", "CAN", "LIN", "1-Wire", "IR (NEC)", "More…")
        var more by rememberSaveable { mutableStateOf(false) }
        val current = when (cfg) {
            is DecoderConfig.Uart -> "UART"
            is DecoderConfig.I2c -> "I²C"
            is DecoderConfig.Spi -> "SPI"
            is DecoderConfig.Can -> "CAN"
            is DecoderConfig.Lin -> "LIN"
            is DecoderConfig.OneWire -> "1-Wire"
            is DecoderConfig.NecIr -> "IR (NEC)"
            is DecoderConfig.Custom -> "More…"
            null -> "Off"
        }
        ChoiceRow(null, kinds, if (more) "More…" else current, { it }, Palette.ok) { k ->
            more = k == "More…" && !more
            if (k != "More…") vm.updateProcessing {
                it.copy(
                    decoder = when (k) {
                        "UART" -> DecoderConfig.Uart()
                        "I²C" -> DecoderConfig.I2c()
                        "SPI" -> DecoderConfig.Spi()
                        "CAN" -> DecoderConfig.Can()
                        "LIN" -> DecoderConfig.Lin()
                        "1-Wire" -> DecoderConfig.OneWire()
                        "IR (NEC)" -> DecoderConfig.NecIr()
                        else -> null
                    },
                )
            }
        }
        if (more || cfg is DecoderConfig.Custom) ProtocolPicker(vm, (cfg as? DecoderConfig.Custom)?.protocol)
        val connection by vm.connection.collectAsState()
        val demo = (connection as? Connection.Connected)?.demo == true
        if (!more || cfg is DecoderConfig.Custom) when (cfg) {
            is DecoderConfig.Custom -> ProtocolSettings(vm, cfg, p, demo)
            is DecoderConfig.Uart -> {
                ChoiceRow("Channel", listOf(1, 2), cfg.channel, { "CH$it" }, Palette.channel(cfg.channel)) { c -> vm.updateProcessing { it.copy(decoder = cfg.copy(channel = c)) } }
                SwitchRow("Detect the baud rate" + (p?.decodedBaud?.let { " (${it.toInt()})" } ?: ""), cfg.autoBaud) { a -> vm.updateProcessing { it.copy(decoder = cfg.copy(autoBaud = a)) } }
                if (!cfg.autoBaud) {
                    ChoiceRow("Baud", listOf(9600.0, 19200.0, 38400.0, 57600.0, 115200.0, 230400.0, 460800.0, 921600.0), cfg.baud, { it.toInt().toString() }, Palette.ok) { b ->
                        vm.updateProcessing { it.copy(decoder = cfg.copy(baud = b)) }
                    }
                }
                ChoiceRow("Parity", listOf(0, 1, 2), cfg.parity, { listOf("None", "Odd", "Even")[it] }, Palette.ok) { v -> vm.updateProcessing { it.copy(decoder = cfg.copy(parity = v)) } }
                ChoiceRow("Data bits", listOf(7, 8, 9), cfg.dataBits, { "$it" }, Palette.ok) { v -> vm.updateProcessing { it.copy(decoder = cfg.copy(dataBits = v)) } }
                SwitchRow("Inverted (RS-232 levels)", cfg.invert) { v -> vm.updateProcessing { it.copy(decoder = cfg.copy(invert = v)) } }
            }
            is DecoderConfig.I2c -> {
                ChoiceRow("SCL", listOf(1, 2), cfg.sclChannel, { "CH$it" }, Palette.ok) { c -> vm.updateProcessing { it.copy(decoder = cfg.copy(sclChannel = c, sdaChannel = 3 - c)) } }
                Text("SDA on CH${cfg.sdaChannel}", color = Palette.textDim, fontSize = 13.sp)
            }
            is DecoderConfig.Spi -> {
                ChoiceRow("Clock", listOf(1, 2), cfg.sckChannel, { "CH$it" }, Palette.ok) { c -> vm.updateProcessing { it.copy(decoder = cfg.copy(sckChannel = c, dataChannel = 3 - c)) } }
                ChoiceRow("Mode", listOf(0, 1, 2, 3), cfg.cpol * 2 + cfg.cpha, { "Mode $it" }, Palette.ok) { m -> vm.updateProcessing { it.copy(decoder = cfg.copy(cpol = m / 2, cpha = m % 2)) } }
                ChoiceRow("Word", listOf(8, 16), cfg.bits, { "$it bit" }, Palette.ok) { b -> vm.updateProcessing { it.copy(decoder = cfg.copy(bits = b)) } }
                SwitchRow("MSB first", cfg.msbFirst) { v -> vm.updateProcessing { it.copy(decoder = cfg.copy(msbFirst = v)) } }
            }
            is DecoderConfig.Can -> {
                ChoiceRow("Channel", listOf(1, 2, MATH_CHANNEL), cfg.channel, { if (it == MATH_CHANNEL) "CH1 − CH2" else "CH$it" }, Palette.channel(cfg.channel)) { c ->
                    vm.updateProcessing {
                        // The differential signal needs the math channel set to CH1 − CH2.
                        val math = if (c == MATH_CHANNEL) org.openosc.core.dsp.MathOperation.SUB else it.math
                        it.copy(decoder = cfg.copy(channel = c, dominantHigh = if (c == MATH_CHANNEL) true else cfg.dominantHigh), math = math)
                    }
                }
                ChoiceRow("Probe on", listOf(true, false), cfg.dominantHigh, { if (it) "CAN-H / differential" else "CAN-L / RX pin" }, Palette.ok) { d ->
                    vm.updateProcessing { it.copy(decoder = cfg.copy(dominantHigh = d)) }
                }
                SwitchRow("Detect the bit rate" + (p?.decodedBaud?.let { " (${formatRate(it)})" } ?: ""), cfg.autoRate) { a -> vm.updateProcessing { it.copy(decoder = cfg.copy(autoRate = a)) } }
                if (!cfg.autoRate) {
                    ChoiceRow("Bit rate", listOf(50e3, 100e3, 125e3, 250e3, 500e3, 1e6), cfg.bitRate, { formatRate(it) }, Palette.ok) { b ->
                        vm.updateProcessing { it.copy(decoder = cfg.copy(bitRate = b)) }
                    }
                }
                Text(
                    "Classic CAN, 11- and 29-bit identifiers, with the CRC and ACK checked. Probe CAN-H against ground, or CAN-H on CH1 and " +
                        "CAN-L on CH2 for the differential signal. Use a time base that fits a whole frame (20–50 µs/div at 500 kbit/s) and " +
                        "enough points for 4 or more samples per bit.",
                    color = Palette.textDim, fontSize = 12.sp,
                )
            }
            is DecoderConfig.Lin -> {
                ChoiceRow("Channel", listOf(1, 2), cfg.channel, { "CH$it" }, Palette.channel(cfg.channel)) { c -> vm.updateProcessing { it.copy(decoder = cfg.copy(channel = c)) } }
                SwitchRow("Detect the baud rate" + (p?.decodedBaud?.let { " (${it.toInt()})" } ?: ""), cfg.autoBaud) { a -> vm.updateProcessing { it.copy(decoder = cfg.copy(autoBaud = a)) } }
                if (!cfg.autoBaud) {
                    ChoiceRow("Baud", listOf(2400.0, 9600.0, 10417.0, 19200.0), cfg.baud, { it.toInt().toString() }, Palette.ok) { b ->
                        vm.updateProcessing { it.copy(decoder = cfg.copy(baud = b)) }
                    }
                }
                Text(
                    "LIN bus against ground (12 V idle): break, sync, the identifier with its parity and the checksum (classic or enhanced). " +
                        "Use the 10× probe setting or a divider for 12 V, and about 1–2 ms/div.",
                    color = Palette.textDim, fontSize = 12.sp,
                )
            }
            is DecoderConfig.OneWire -> {
                ChoiceRow("Channel", listOf(1, 2), cfg.channel, { "CH$it" }, Palette.channel(cfg.channel)) { c -> vm.updateProcessing { it.copy(decoder = cfg.copy(channel = c)) } }
                Text("Standard speed. Use about 50–200 µs/div and enough points that a sample is shorter than 2 µs.", color = Palette.textDim, fontSize = 12.sp)
            }
            is DecoderConfig.NecIr -> {
                ChoiceRow("Channel", listOf(1, 2), cfg.channel, { "CH$it" }, Palette.channel(cfg.channel)) { c -> vm.updateProcessing { it.copy(decoder = cfg.copy(channel = c)) } }
                SwitchRow("Receiver output (active low)", cfg.activeLow) { v -> vm.updateProcessing { it.copy(decoder = cfg.copy(activeLow = v)) } }
                Text("Probe the output of an IR receiver module (TSOP and similar). One code takes about 70 ms: use 10 ms/div and a falling-edge trigger.", color = Palette.textDim, fontSize = 12.sp)
            }
            null -> Unit
        }
        if (demo && !more && cfg !is DecoderConfig.Custom) {
            // The demo can put a bus on CH2, with the scope set up to catch one message.
            var sig by rememberSaveable { mutableStateOf("PWM") }
            ChoiceRow("Demo CH2", listOf("PWM", "UART", "CAN", "LIN"), sig, { it }, Palette.channel(2)) { k ->
                sig = k
                val e = vm.engine.value ?: return@ChoiceRow
                e.command("DEMO:SIG2 $k")
                if (k == "PWM") return@ChoiceRow
                e.setTriggerSource(2)
                e.setTriggerSlope(k == "CAN")
                e.setTriggerLevel(if (k == "CAN") 3.0 else 1.65)
                e.setTimeScale(
                    when (k) {
                        "UART" -> 200e-6
                        "CAN" -> 20e-6
                        else -> 500e-6
                    },
                )
                e.setTriggerPosition(10.0)
                vm.updateProcessing {
                    it.copy(
                        decoder = when (k) {
                            "UART" -> DecoderConfig.Uart(channel = 2)
                            "CAN" -> DecoderConfig.Can(channel = 2)
                            else -> DecoderConfig.Lin(channel = 2)
                        },
                    )
                }
            }
        }
        if (cfg != null) DecodedItems(vm, p?.decoded.orEmpty(), p?.decodeNote, can = cfg is DecoderConfig.Can)
    }
}

@Composable
private fun CursorPanel(vm: AppViewModel, onClose: () -> Unit) {
    val view by vm.view.collectAsState()
    Panel("Cursors", onClose) {
        ChoiceRow(null, CursorMode.entries.toList(), view.cursors, {
            when (it) {
                CursorMode.OFF -> "Off"
                CursorMode.TIME -> "Time"
                CursorMode.VOLTAGE -> "Voltage"
                CursorMode.BOTH -> "Both"
            }
        }, Palette.cursor) { m -> vm.updateView { it.copy(cursors = m) } }
        ChoiceRow("Voltage cursors on", listOf(1, 2, MATH_CHANNEL), view.cursorChannel, { chName(it) }, Palette.cursor) { c -> vm.updateView { it.copy(cursorChannel = c) } }
        Text("Drag a cursor line on the plot. Readouts show absolute values, the difference and 1/Δt. The time cursors follow the traces: a dot marks each crossing, with the change between them.", color = Palette.textDim, fontSize = 12.sp)
    }
}

/** Low and high limits on the followed measurement, with an alarm and a count of the frames outside. */
@Composable
private fun LimitSection(vm: AppViewModel, t: TrendTarget, limits: org.openosc.android.TrendLimits, stats: org.openosc.android.LimitStats) {
    var lowText by remember(t) { mutableStateOf(limits.low?.let { Units.format(it, "", 5).trim() } ?: "") }
    var highText by remember(t) { mutableStateOf(limits.high?.let { Units.format(it, "", 5).trim() } ?: "") }
    fun apply() = vm.setTrendLimits(limits.copy(low = Units.parse(lowText), high = Units.parse(highText)))
    SectionTitle("Limits: alarm outside them")
    Row {
        OutlinedTextField(
            value = lowText,
            onValueChange = { lowText = it },
            label = { Text("Low (${t.measurement.unit})") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { apply() }),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        OutlinedTextField(
            value = highText,
            onValueChange = { highText = it },
            label = { Text("High (${t.measurement.unit})") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { apply() }),
            modifier = Modifier.weight(1f),
        )
    }
    Row {
        ActionButton("Watch") { apply() }
        ActionButton("Clear", Palette.bad) {
            lowText = ""
            highText = ""
            vm.setTrendLimits(limits.copy(low = null, high = null))
        }
    }
    SwitchRow("Beep and vibrate", limits.beep) { vm.setTrendLimits(limits.copy(beep = it)) }
    SwitchRow("Stop on the first one (keeps that frame)", limits.stop) { vm.setTrendLimits(limits.copy(stop = it)) }
    if (limits.low != null || limits.high != null) {
        val text = if (stats.outside == 0) {
            "All ${stats.checked} frames inside."
        } else {
            val ago = stats.lastAt?.let { (System.currentTimeMillis() - it) / 1000 } ?: 0
            "${stats.outside} of ${stats.checked} frames outside; worst ${Units.format(stats.worst, t.measurement.unit, 5)}, the last ${ago} s ago."
        }
        Text(text, color = if (stats.outside == 0) Palette.ok else Palette.bad, fontSize = 13.sp, modifier = Modifier.testTag("limit-status"))
    }
}

@Composable
private fun MeasurePanel(vm: AppViewModel, p: ProcessedFrame?, onClose: () -> Unit) {
    val view by vm.view.collectAsState()
    val target by vm.trendTarget.collectAsState()
    val trend by vm.trend.collectAsState()
    val limits by vm.trendLimits.collectAsState()
    val limitStats by vm.limitStats.collectAsState()
    var histogram by remember { mutableStateOf(false) }
    var saveNote by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { saveNote = it }
    Panel("Measurements (all samples, on the phone)", onClose) {
        SwitchRow("Show on the plot", view.showMeasurements) { v -> vm.updateView { it.copy(showMeasurements = v) } }
        SectionTitle("Follow one measurement over time")
        FlowRow {
            Choice("Off", target == null) { vm.setTrend(null) }
            for (ch in listOf(1, 2)) for (m in view.measurements) {
                val t = TrendTarget(ch, m)
                Choice("CH$ch ${m.label}", target == t, Palette.channel(ch)) { vm.setTrend(t) }
            }
        }
        target?.let { t ->
            if (trend.size >= 2) {
                TrendChart(trend, t.measurement.unit, Modifier.fillMaxWidth().height(110.dp), limits.low, limits.high)
                val vals = trend.map { it.second }
                val mean = vals.average()
                val sd = kotlin.math.sqrt(vals.sumOf { (it - mean) * (it - mean) } / (vals.size - 1).coerceAtLeast(1))
                Text(
                    "min ${Units.format(vals.min(), t.measurement.unit, 5)}  max ${Units.format(vals.max(), t.measurement.unit, 5)}  mean ${Units.format(mean, t.measurement.unit, 5)}  σ ${Units.format(sd, t.measurement.unit, 3)}  n ${vals.size}",
                    color = Palette.textDim,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
                SwitchRow("Histogram (jitter, noise, two states)", histogram) { histogram = it }
                if (histogram) TrendHistogram(vals, t.measurement.unit, Modifier.fillMaxWidth().height(90.dp))
                ActionButton("Export CSV") {
                    val head = "time_iso,seconds,${chName(t.channel)}_${t.measurement.name.lowercase()}_${t.measurement.unit.ifEmpty { "value" }}\n"
                    val start = trend.first().first
                    val body = trend.joinToString("\n") { (ms, v) ->
                        "${java.time.Instant.ofEpochMilli(ms)},${"%.3f".format(java.util.Locale.ROOT, (ms - start) / 1000.0)},$v"
                    }
                    saveCsv("openosc-trend-${stamp()}.csv", (head + body + "\n").toByteArray())
                }
                saveNote?.let { Text(it, color = Palette.textDim, fontSize = 11.sp) }
            } else {
                Text("Collecting…", color = Palette.textDim, fontSize = 12.sp)
            }
            LimitSection(vm, t, limits, limitStats)
        }
        SectionTitle("Shown measurements")
        FlowRow {
            for (m in Measurement.entries) {
                val on = m in view.measurements
                Choice(m.label, on) {
                    vm.updateView { v -> v.copy(measurements = if (on) v.measurements - m else v.measurements + m) }
                }
            }
        }
        ChoiceRow("RMS values in", LevelUnit.entries, view.levels, { it.label }) { u -> vm.updateView { it.copy(levels = u) } }
        p?.measurements?.toSortedMap()?.forEach { (ch, set) ->
            SectionTitle(chName(ch))
            FlowRow {
                for (m in Measurement.entries) {
                    Text("${m.label} ${view.measured(ch, m, set[m])}   ", color = Palette.channel(ch), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
            }
        }
    }
}

/** Named setups on the phone: save the instrument's channels, time base and trigger, recall with one tap. */
@Composable
private fun SetupsSection(vm: AppViewModel) {
    val setups by vm.setups.collectAsState()
    var name by remember { mutableStateOf("") }
    SectionTitle("Saved setups")
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Name, e.g. CAN on the car") },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        ActionButton("Save") {
            if (vm.saveSetup(name)) name = ""
        }
    }
    if (setups.isEmpty()) {
        Text("Channels, time base, trigger and sweep, kept on the phone.", color = Palette.textDim, fontSize = 12.sp)
    }
    for (s in setups) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(s.name, color = Palette.text, fontSize = 14.sp)
                Text(
                    "${Units.format(s.settings.timeScale, "s", 3)}/div  CH1 ${Units.format(s.settings.channel(1).scale, "V", 2)}" +
                        (if (s.settings.channel(2).enabled) "  CH2 ${Units.format(s.settings.channel(2).scale, "V", 2)}" else "") +
                        "  ${s.settings.triggerMode} CH${s.settings.triggerSource}",
                    color = Palette.textDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                )
            }
            SmallButton("Recall") { vm.recallSetup(s) }
            Spacer(Modifier.width(4.dp))
            SmallButton("✕") { vm.deleteSetup(s.name) }
        }
    }
}

@Composable
private fun DisplayPanel(vm: AppViewModel, onClose: () -> Unit) {
    val view by vm.view.collectAsState()
    val processing by vm.processing.collectAsState()
    val reference by vm.reference.collectAsState()
    Panel("Display and processing", onClose) {
        SwitchRow("XY mode (CH1 horizontal, CH2 vertical)", view.xy) { v -> vm.updateView { it.copy(xy = v) } }
        SwitchRow("sin(x)/x reconstruction when zoomed in", view.sinc) { v -> vm.updateView { it.copy(sinc = v) } }
        ChoiceRow("Persistence (afterglow)", listOf(0, 4, 8, 16, 32), view.persistence, { if (it == 0) "Off" else "$it" }) { n -> vm.updateView { it.copy(persistence = n) } }
        ChoiceRow("Averaging", listOf(1, 2, 4, 8, 16, 64), processing.averaging, { if (it == 1) "Off" else "$it" }) { n -> vm.updateProcessing { it.copy(averaging = n) } }
        val engineNow by vm.engine.collectAsState()
        ChoiceRow("Equivalent-time sampling (repetitive signals)", listOf(1, 4, 8, 16), processing.ets, { if (it == 1) "Off" else "×$it" }) { n ->
            val src = engineNow?.settings?.value?.triggerSource ?: 1
            vm.updateProcessing { it.copy(ets = n, etsChannel = src) }
        }
        if (processing.ets > 1) {
            Text(
                "Frames that trigger at different fractions of a sample are merged into a grid ${processing.ets}× finer, for edges and fast signals " +
                    "that repeat exactly. It shows once 60 % of the grid is filled (the ETS tag); a change of time base starts again.",
                color = Palette.textDim,
                fontSize = 12.sp,
            )
        }
        ChoiceRow("Points per channel", listOf(1024, 4096, 16384, 65536), view.resolution, { if (it >= 1024) "${it / 1024}K" else "$it" }) { n -> vm.updateView { it.copy(resolution = n) } }
        val hdAvailable = engineNow?.hdAvailable?.collectAsState()?.value == true
        if (hdAvailable) {
            SwitchRow("High definition: every point is the mean of its samples", view.hd) { v -> vm.updateView { it.copy(hd = v) } }
            if (view.hd) Text("Less noise and finer steps than 8 bits when a point stands for many samples. Narrow glitches disappear in the mean.", color = Palette.textDim, fontSize = 12.sp)
        }
        SwitchRow("Record overview strip", view.showOverview) { v -> vm.updateView { it.copy(showOverview = v) } }
        SwitchRow("Controls on the left (on a tablet or a phone on its side)", view.controlsLeft) { v -> vm.updateView { it.copy(controlsLeft = v) } }
        SwitchRow("Signal hints", view.showInsight) { v -> vm.updateView { it.copy(showInsight = v) } }
        SwitchRow("Multimeter reading on the scope", view.meterOverlay) { v -> vm.updateView { it.copy(meterOverlay = v) } }
        val volumeKeys by vm.volumeKeys.collectAsState()
        SwitchRow("Volume keys or a Bluetooth shutter remote: up = RUN/STOP, down = SINGLE", volumeKeys) { vm.setVolumeKeys(it) }
        val autoFloat by vm.autoFloat.collectAsState()
        SectionTitle("Floating window")
        SwitchRow("Float when leaving the app (keep the trace or reading over a datasheet)", autoFloat) { vm.setAutoFloat(it) }
        ActionButton("Float now") { vm.requestPip(AppViewModel.PipContent.SCOPE) }
        SetupsSection(vm)
        SectionTitle("Reference waveform")
        FlowRow {
            ActionButton("Capture REF") { vm.captureReference() }
            if (reference.isNotEmpty()) ActionButton("Clear REF", Palette.bad) { vm.clearReference() }
        }
        Text("More points give finer FFT and decoding, at a lower frame rate over Wi-Fi.", color = Palette.textDim, fontSize = 12.sp)
    }
}

@Composable
private fun PowerPanel(vm: AppViewModel, p: ProcessedFrame?, onClose: () -> Unit) {
    val processing by vm.processing.collectAsState()
    val cfg = processing.power
    Panel("Power analysis (single phase)", onClose) {
        SwitchRow("Compute power from a voltage and a current channel", cfg != null) { on ->
            vm.updateProcessing { it.copy(power = if (on) PowerConfig() else null) }
        }
        if (cfg != null) {
            ChoiceRow("Voltage on", listOf(1, 2), cfg.voltageChannel, { "CH$it" }) { ch ->
                vm.updateProcessing { it.copy(power = cfg.copy(voltageChannel = ch, currentChannel = 3 - ch)) }
            }
            ChoiceRow(
                "Current probe (CH${cfg.currentChannel})",
                listOf(1.0, 10.0, 100.0, 1000.0),
                cfg.ampsPerVolt,
                { when (it) { 1.0 -> "1 V/A"; 10.0 -> "100 mV/A"; 100.0 -> "10 mV/A"; else -> "1 mV/A" } },
            ) { k -> vm.updateProcessing { it.copy(power = cfg.copy(ampsPerVolt = k)) } }
            p?.power?.let { pw ->
                FlowRow {
                    for ((label, value) in listOf(
                        "Vrms" to Units.format(pw.vrms, "V", 4),
                        "Irms" to Units.format(pw.irms, "A", 4),
                        "P" to Units.format(pw.real, "W", 4),
                        "S" to Units.format(pw.apparent, "VA", 4),
                        "Q" to Units.format(pw.reactive, "var", 4),
                        "PF" to "%.3f".format(pw.powerFactor),
                        "φ" to (pw.phaseDeg?.let { "%.1f°".format(it) } ?: "--"),
                        "f" to Units.format(pw.frequency, "Hz", 4),
                    )) {
                        Text("$label $value   ", color = Palette.warn, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    }
                }
                Text(
                    if (pw.periods > 0) "Over ${pw.periods} whole periods. Positive φ and Q: the current lags (inductive)." else "No whole period in view: widen the timebase for exact values.",
                    color = Palette.textDim,
                    fontSize = 12.sp,
                )
            }
            Text("Safety: measure mains only with suitable isolated probes and a rated current clamp.", color = Palette.bad, fontSize = 12.sp)
        }
    }
}

@Composable
private fun CapturePanel(vm: AppViewModel, onClose: () -> Unit) {
    val size by vm.historySize.collectAsState()
    val index by vm.historyIndex.collectAsState()
    val mask by vm.mask.collectAsState()
    val stats by vm.maskStats.collectAsState()
    val reference by vm.reference.collectAsState()
    Panel("History and mask test", onClose) {
        SectionTitle("History: the last ${AppViewModel.HISTORY_FRAMES} frames stay on the phone")
        if (size == 0) {
            Text("No frames yet.", color = Palette.textDim, fontSize = 12.sp)
        } else {
            val i = index ?: (size - 1)
            Slider(
                value = i.toFloat(),
                onValueChange = { vm.showHistory(it.toInt().coerceIn(0, size - 1)) },
                valueRange = 0f..(size - 1).coerceAtLeast(1).toFloat(),
                steps = (size - 2).coerceAtLeast(0),
            )
            FlowRow {
                SmallButton("◀") { vm.showHistory((i - 1).coerceAtLeast(0)) }
                Spacer(Modifier.width(6.dp))
                SmallButton("▶") { vm.showHistory((i + 1).coerceAtMost(size - 1)) }
                Spacer(Modifier.width(6.dp))
                ActionButton(if (index == null) "Live" else "Back to live") { vm.showHistory(null) }
                ActionButton("Clear", Palette.bad) { vm.clearHistory() }
            }
            Text(if (index == null) "Showing live. Drag to look back." else "Frame ${i + 1} of $size", color = Palette.textDim, fontSize = 12.sp)
        }

        SectionTitle("Mask test against REF")
        if (reference.isEmpty()) {
            Text("Capture a reference first (Display → Capture REF), or load a CSV as REF under Tools.", color = Palette.textDim, fontSize = 12.sp)
        }
        SwitchRow("Test every frame against REF", mask.enabled) { on ->
            vm.mask.value = mask.copy(enabled = on)
            vm.resetMask()
        }
        ChoiceRow("Tolerance", listOf(0.2, 0.4, 0.8, 1.5), mask.toleranceDiv, { "± $it div" }) { t -> vm.mask.value = mask.copy(toleranceDiv = t) }
        SwitchRow("Stop on the first failure (keeps the glitch)", mask.stopOnFail) { v -> vm.mask.value = mask.copy(stopOnFail = v) }
        SwitchRow("Beep and vibrate on failure", mask.beep) { v -> vm.mask.value = mask.copy(beep = v) }
        if (stats.tested > 0) {
            Text(
                "${stats.tested} frames tested, ${stats.failed} failed" +
                    (stats.last?.let { r -> ". Last: ${r.outside} of ${r.checked} points outside, worst ${"%.2f".format(r.worstDiv)} div" + (r.worstAt?.let { t -> " at ${Units.format(t, "s", 3)}" } ?: "") } ?: ""),
                color = if (stats.failed > 0) Palette.bad else Palette.ok,
                fontSize = 12.sp,
            )
            ActionButton("Reset counts") { vm.resetMask() }
        }

        HuntSection(vm)
    }
}

/** The odd-frame hunter: learns what normal frames look like and keeps the ones that differ. */
@Composable
private fun HuntSection(vm: AppViewModel) {
    val hunt by vm.hunt.collectAsState()
    val st by vm.huntState.collectAsState()
    val frozen by vm.frozen.collectAsState()
    SectionTitle("Odd-frame hunter (no reference needed)")
    Text(
        "Learns what normal frames look like (levels, timing and the trace's shape) and keeps every frame that differs: " +
            "for intermittent faults, a glitch once a minute, a supply that dips now and then.",
        color = Palette.textDim,
        fontSize = 12.sp,
    )
    SwitchRow("Hunt for odd frames", hunt.enabled) { vm.setHunt(hunt.copy(enabled = it)) }
    ChoiceRow("Sensitivity", listOf(8.0, 6.0, 4.5), hunt.sensitivity, { if (it == 8.0) "Relaxed" else if (it == 6.0) "Normal" else "Keen" }) {
        vm.setHunt(hunt.copy(sensitivity = it))
    }
    SwitchRow("Stop on the first odd frame", hunt.stopOnFind) { vm.setHunt(hunt.copy(stopOnFind = it)) }
    SwitchRow("Beep and vibrate", hunt.beep) { vm.setHunt(hunt.copy(beep = it)) }
    val connection by vm.connection.collectAsState()
    if (hunt.enabled && (connection as? Connection.Connected)?.demo == true) {
        ActionButton("Demo: make a glitch") { vm.engine.value?.command("DEMO:GLITCH 1") }
    }
    if (hunt.enabled || st.checked > 0) {
        val status = when {
            st.learning < 1.0 -> "Learning what normal looks like… ${(st.learning * 100).toInt()} %"
            else -> "${st.checked} frames checked, ${st.findings.size} odd" + if (st.relearned > 0) " (learned again after ${st.relearned} lasting change${if (st.relearned > 1) "s" else ""})" else ""
        }
        Text(status, color = if (st.findings.isNotEmpty()) Palette.warn else Palette.ok, fontSize = 12.sp, modifier = Modifier.testTag("hunt-status"))
    }
    val fmt = remember { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()) }
    for (f in st.findings.take(10)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(fmt.format(java.util.Date(f.anomaly.atMs)) + "  ·  " + "%.0f σ".format(f.anomaly.score), color = Palette.textDim, fontSize = 11.sp)
                Text(f.anomaly.text, color = Palette.text, fontSize = 12.sp)
            }
            SmallButton("Show") { vm.showFinding(f) }
        }
    }
    if (st.findings.isNotEmpty() || frozen != null) {
        FlowRow {
            if (frozen != null) ActionButton("Back to live") { vm.showFinding(null) }
            if (st.findings.isNotEmpty()) ActionButton("Clear", Palette.bad) { vm.resetHunt() }
        }
    }
}

private val TRIGGER_TYPES = linkedMapOf("EDGE" to "Edge", "PULS" to "Pulse width", "RUNT" to "Runt", "SLOP" to "Rise/fall", "VID" to "Video")
private val WHEN_LABELS = mapOf("ANY" to "Any", "LESS" to "Shorter", "GRE" to "Longer", "INS" to "Between", "OUTS" to "Outside")

@Composable
private fun VideoTrigger(e: ScopeEngine) {
    var standard by remember { mutableStateOf("PAL") }
    var sync by remember { mutableStateOf("FIEL") }
    var line by remember { mutableStateOf(1) }
    LaunchedEffect(e) {
        e.query("TRIG:VID:STAN?") { r -> r?.trim()?.uppercase()?.let { standard = if (it.startsWith("NTSC")) "NTSC" else "PAL" } }
        e.query("TRIG:VID:SYNC?") { r -> r?.trim()?.uppercase()?.let { sync = it } }
        e.query("TRIG:VID:LINE?") { r -> r?.trim()?.toIntOrNull()?.let { line = it } }
    }
    ChoiceRow("Standard", listOf("PAL", "NTSC"), standard, { if (it == "PAL") "PAL/SECAM" else it }, Palette.trigger) {
        standard = it
        e.command("TRIG:VID:STAN $it")
    }
    val syncs = linkedMapOf("FIEL" to "Any field", "ODD" to "Field 1", "EVEN" to "Field 2", "ALIN" to "Any line", "LINE" to "Line")
    ChoiceRow("Sync on", syncs.keys.toList(), syncs.keys.firstOrNull { sync.startsWith(it) } ?: "FIEL", { syncs[it] ?: it }, Palette.trigger) {
        sync = it
        e.command("TRIG:VID:SYNC $it")
    }
    if (sync.startsWith("LINE")) {
        val max = if (standard == "NTSC") 525 else 625
        Stepper("Line", line.toString(), Palette.trigger, {
            line = (line - 1).coerceAtLeast(1)
            e.command("TRIG:VID:LINE $line")
        }, {
            line = (line + 1).coerceAtMost(max)
            e.command("TRIG:VID:LINE $line")
        }) {
            SmallButton("+10") {
                line = (line + 10).coerceAtMost(max)
                e.command("TRIG:VID:LINE $line")
            }
        }
    }
    Text("Set the polarity to the sync pulses (negative for normal video) and the level halfway between sync tip and blanking.", color = Palette.textDim, fontSize = 12.sp)
}

/** A bit rate as 500k, 83.3k or 1M. */
private fun formatRate(r: Double): String = when {
    r >= 1e6 -> "%.3g".format(java.util.Locale.ROOT, r / 1e6).trimEnd('0').trimEnd('.') + "M"
    r >= 1e3 -> "%.3g".format(java.util.Locale.ROOT, r / 1e3).let { if (it.contains('.')) it.trimEnd('0').trimEnd('.') else it } + "k"
    else -> r.toInt().toString()
}
