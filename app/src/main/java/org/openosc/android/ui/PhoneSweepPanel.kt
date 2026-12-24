@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import android.graphics.Paint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.Connection
import org.openosc.android.audio.MicToneMeter
import org.openosc.core.bode.BodeAnalysis
import org.openosc.core.bode.ImpedanceAnalysis
import org.openosc.core.bode.ImpedanceKind
import org.openosc.core.bode.ImpedancePoint
import org.openosc.core.bode.ImpedanceSummary
import org.openosc.core.bode.PhoneSweepMath
import org.openosc.core.bode.SweepMode
import org.openosc.core.bode.SweepPlan
import org.openosc.core.bode.ToneMeter
import org.openosc.core.demo.DemoToneMeter
import org.openosc.core.scope.Units
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

private val RANGES = listOf(10.0 to 10_000.0, 20.0 to 20_000.0, 100.0 to 100_000.0, 10.0 to 1_000.0)
private val DENSITIES = listOf(5, 10, 20)
private val AVERAGES = listOf(1, 2, 4)
private val SWEEP_SENSE = listOf(10.0, 100.0, 1_000.0, 10_000.0)
private val DEMO_IMPEDANCE = listOf("SPEAKER" to "Woofer", "CAP" to "1 µF capacitor", "IND" to "100 mH coil", "RES" to "1 kΩ resistor")

private fun rangeName(r: Pair<Double, Double>) = "${Units.format(r.first, "Hz", 2)} – ${Units.format(r.second, "Hz", 2)}".replace(".0 ", " ")

/**
 * Sweeps driven by the phone, for any firmware with a generator: the phone steps the
 * generator, ranges the scope and measures CH2/CH1 at every frequency. Two jobs: a Bode plot
 * of a circuit, or the impedance curve of a part (with loudspeaker Thiele–Small parameters).
 * [header] goes above the plot.
 */
@Composable
fun PhoneSweepPanel(vm: AppViewModel, header: @Composable () -> Unit) {
    val ps = vm.phoneSweep.collectAsState().value ?: return
    val engine by vm.engine.collectAsState()
    val connection by vm.connection.collectAsState()
    val demo = (connection as? Connection.Connected)?.demo == true
    val st by ps.state.collectAsState()
    var mode by rememberSaveable { mutableStateOf(SweepMode.RESPONSE) }
    var range by remember { mutableStateOf(RANGES[1]) }
    var density by rememberSaveable { mutableStateOf(10) }
    var averages by rememberSaveable { mutableStateOf(2) }
    var sense by rememberSaveable { mutableStateOf(100.0) }
    var demoPart by rememberSaveable { mutableStateOf("SPEAKER") }
    var reText by rememberSaveable { mutableStateOf("") }
    var showSetup by rememberSaveable { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { note = it }
    val context = LocalContext.current

    fun plan() = SweepPlan(startHz = range.first, stopHz = range.second, pointsPerDecade = density, averages = averages, mode = mode, senseOhms = sense)

    fun launch(calibrate: Boolean, tone: ToneMeter?) {
        if (demo) {
            val part = when {
                calibrate || mode == SweepMode.ACOUSTIC -> "THRU"
                mode == SweepMode.RESPONSE -> "FILTER"
                else -> demoPart
            }
            engine?.command("DEMO:PART $part,${sense.toInt()}")
        }
        showSetup = false
        note = null
        ps.start(plan(), calibrate, tone)
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val mic = if (granted) MicToneMeter.open(context) else null
        if (mic != null) {
            launch(false, mic)
        } else {
            note = "The acoustic sweep needs the microphone."
        }
    }

    fun start(calibrate: Boolean) {
        if (mode != SweepMode.ACOUSTIC || calibrate) return launch(calibrate, null)
        if (demo) return launch(false, DemoToneMeter())
        if (!MicToneMeter.hasPermission(context)) {
            askMic.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        val mic = MicToneMeter.open(context)
        if (mic == null) note = "The microphone could not be opened." else launch(false, mic)
    }

    val resultMode = st.plan.mode
    val hasResults = st.samples.isNotEmpty() && !st.calibrating

    val impedance = resultMode == SweepMode.IMPEDANCE
    val points = remember(st.samples, st.calibration, resultMode) { if (impedance) emptyList() else st.response() }
    val summary = remember(points) { BodeAnalysis.analyze(points) }
    val impedancePoints = remember(st.samples, st.calibration, resultMode) { if (impedance) st.impedance() else emptyList() }
    val re = Units.parse(reText)?.takeIf { it > 0 }
    val impedanceSummary = remember(impedancePoints, re) { if (impedance) ImpedanceAnalysis.analyze(impedancePoints, re) else null }

    val columns = bodeColumns()
    val plotPane: @Composable () -> Unit = {
        header()
        if (st.running) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tag(if (st.calibrating) "CAL" else "SWEEP", if (st.calibrating) Palette.warn else Palette.ok)
                Text(
                    "  Point ${st.step} of ${st.total}" + (st.currentHz?.let { " · ${Units.format(it, "Hz", 3)}" } ?: ""),
                    color = Palette.text,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                CompactButton("Stop", Palette.bad) { ps.stop() }
            }
            LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
        }
        st.message?.let { Text(it, color = if (it.startsWith("Thru")) Palette.ok else Palette.warn, fontSize = 12.sp) }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }

        // Results first; on a phone the setup folds away once there is something to look at.
        when {
            !hasResults -> if (columns > 1) BodePlot(emptyList(), null, Modifier.fillMaxWidth().height(bodePlotHeight()), emptyText = "The curve appears here once a sweep runs.")
            impedance -> ImpedancePlot(impedancePoints, impedanceSummary, Modifier.fillMaxWidth().height(bodePlotHeight()).testTag("impedance-plot"))
            else -> BodePlot(points, summary, Modifier.fillMaxWidth().height(bodePlotHeight()).testTag("phone-bode-plot"), emptyText = "Measuring…")
        }
    }

    val setupPane: @Composable () -> Unit = {
        if (hasResults) {
            if (impedance) {
                impedanceSummary?.let { ImpedanceCard(it, st.plan.senseOhms) }
            } else {
                summary?.let { SummaryCard(it) }
                if (resultMode == SweepMode.ACOUSTIC) {
                    Text(
                        "Level relative to the loudest point, no phase. Phone microphones roll off below about 100 Hz and above 10 kHz, " +
                            "so treat the ends with care; the lower −3 dB corner of a woofer is its F3.",
                        color = Palette.textDim,
                        fontSize = 12.sp,
                    )
                }
            }
            if (!st.running) FlowRow {
                ActionButton("Sweep again", Palette.ok) { start(false) }
                if (columns == 1) ActionButton(if (showSetup) "Hide setup" else "Setup") { showSetup = !showSetup }
                val csv = { PhoneSweepMath.toCsv(st.samples, resultMode, st.plan.senseOhms, st.calibration).toByteArray() }
                val name = when (resultMode) {
                    SweepMode.RESPONSE -> "openosc-sweep"
                    SweepMode.IMPEDANCE -> "openosc-impedance"
                    SweepMode.ACOUSTIC -> "openosc-acoustic"
                }
                ActionButton("Export CSV") { saveCsv("$name-${stamp()}.csv", csv()) }
                ActionButton("Share") { note = shareBytes(context, "$name-${stamp()}.csv", "text/csv", csv())?.let { "Share failed: $it" } }
            }
        }

        if (!st.running && (!hasResults || showSetup || columns > 1)) {
            ChoiceRow("Measure", SweepMode.entries.toList(), mode, { it.label }) { mode = it }
            Text(
                when (mode) {
                    SweepMode.RESPONSE ->
                        "Wiring: generator output into the circuit and to CH1, the circuit's output to CH2, grounds to COM. " +
                            "The phone steps the generator, picks the time base and V/div for every frequency, and measures gain and phase from both channels."
                    SweepMode.IMPEDANCE ->
                        "Wiring: generator output → sense resistor → part → COM. CH1 on the part (between the resistor and the part), CH2 on the generator output. " +
                            "Pick a sense resistor near the part's impedance: 10–100 Ω for a loudspeaker, more for small capacitors and coils."
                    SweepMode.ACOUSTIC ->
                        "Wiring: generator output → amplifier → loudspeaker, CH1 on the amplifier input. Hold the phone's microphone 2–5 cm from the " +
                            "centre of the cone (near field) in a quiet room. The phone hears each tone and plots the level against frequency."
                },
                color = Palette.textDim,
                fontSize = 12.sp,
            )
            ChoiceRow("Range", RANGES, range, ::rangeName) { range = it }
            ChoiceRow("Points per decade", DENSITIES, density, { "$it" }) { density = it }
            ChoiceRow("Frames per point", AVERAGES, averages, { "$it" }) { averages = it }
            if (mode == SweepMode.IMPEDANCE) {
                ChoiceRow("Sense resistor", SWEEP_SENSE, sense, { Units.format(it, "Ω", 3) }) { sense = it }
                OutlinedTextField(
                    value = reText,
                    onValueChange = { reText = it },
                    label = { Text("Loudspeaker DC resistance (optional, from the meter's Ω range)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (demo) {
                    SectionTitle("Demo part")
                    FlowRow { for ((code, label) in DEMO_IMPEDANCE) Choice(label, code == demoPart) { demoPart = code } }
                }
            } else if (demo) {
                Text(
                    if (mode == SweepMode.RESPONSE) "Demo: a two-pole 1 kHz low-pass filter sits between CH1 and CH2." else "Demo: the microphone hears a closed-box woofer.",
                    color = Palette.textDim,
                    fontSize = 12.sp,
                )
            }
            FlowRow {
                ActionButton("Start sweep", Palette.ok) { start(false) }
                if (mode != SweepMode.ACOUSTIC) ActionButton("Thru calibration") { start(true) }
                if (st.calibration != null && mode != SweepMode.ACOUSTIC) ActionButton("Clear calibration", Palette.warn) { ps.clearCalibration() }
            }
            if (mode != SweepMode.ACOUSTIC) Text(
                if (st.calibration != null) {
                    "Calibrated: ${st.calibration!!.size} points. Results are corrected for the difference between the two channels."
                } else {
                    "Thru calibration (optional): clip CH1 and CH2 to the generator output and run it once; later sweeps divide out the channel mismatch."
                },
                color = Palette.textDim,
                fontSize = 12.sp,
            )
        }
    }
    AdaptivePanes(listOf(plotPane, setupPane), columns, BODE_WEIGHTS, modifier = Modifier.background(Palette.background))
}

@Composable
private fun ImpedanceCard(s: ImpedanceSummary, sense: Double) {
    Column(Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(12.dp)).padding(12.dp)) {
        Text(s.kind.label, color = Palette.accent, fontWeight = FontWeight.Bold, fontSize = 20.sp)
        val main = when (s.kind) {
            ImpedanceKind.RESISTOR -> s.resistance?.let { Units.format(it, "Ω", 4) }
            ImpedanceKind.CAPACITOR -> s.capacitance?.let { Units.format(it, "F", 3) }
            ImpedanceKind.INDUCTOR -> s.inductance?.let { Units.format(it, "H", 3) }
            ImpedanceKind.SPEAKER -> s.speaker?.let { "Fs ${Units.format(it.fsHz, "Hz", 3)}   Qts ${"%.2f".format(it.qts)}" }
            ImpedanceKind.SERIES_RESONANCE, ImpedanceKind.PARALLEL_RESONANCE -> s.resonanceHz?.let { "f₀ ${Units.format(it, "Hz", 4)}" }
            ImpedanceKind.UNKNOWN -> null
        }
        main?.let { Text(it, color = Palette.text, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 26.sp) }
        val sp = s.speaker
        val lines = buildList {
            if (sp != null) {
                add("Re ${Units.format(sp.reOhms, "Ω", 3)}" + if (sp.reMeasured) " (meter)" else " (from the sweep; enter the meter's value for better Q)")
                add("Zmax ${Units.format(sp.zMaxOhms, "Ω", 3)} at Fs")
                add("Qms ${"%.2f".format(sp.qms)}   Qes ${"%.2f".format(sp.qes)}   Qts ${"%.3f".format(sp.qts)}")
                add("f1 ${Units.format(sp.f1Hz, "Hz", 3)}   f2 ${Units.format(sp.f2Hz, "Hz", 3)}")
                sp.leHenry?.let { add("Le ≈ ${Units.format(it, "H", 2)} (top of the sweep)") }
            }
            s.capacitance?.takeIf { s.kind != ImpedanceKind.CAPACITOR }?.let { add("C ${Units.format(it, "F", 3)}") }
            s.inductance?.takeIf { s.kind != ImpedanceKind.INDUCTOR }?.let { add("L ${Units.format(it, "H", 3)}") }
            s.esr?.let { add((if (s.kind == ImpedanceKind.INDUCTOR) "Winding R " else "ESR ") + Units.format(it, "Ω", 3)) }
            s.q?.takeIf { s.kind != ImpedanceKind.SPEAKER }?.let { add("Q ${"%.1f".format(it)}") }
            add("|Z| ${Units.format(s.minOhms, "Ω", 3)} at ${Units.format(s.minHz, "Hz", 3)} … ${Units.format(s.maxOhms, "Ω", 3)} at ${Units.format(s.maxHz, "Hz", 3)}")
        }
        for (l in lines) Text(l, color = Palette.textDim, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        if (s.maxOhms > 30 * sense || s.minOhms < sense / 30) {
            Text("Part of the curve is far from the ${Units.format(sense, "Ω", 3)} sense resistor; a closer value gives cleaner numbers there.", color = Palette.warn, fontSize = 12.sp)
        }
    }
}

/** |Z| on a log axis (left) and its phase (right) against log frequency. */
@Composable
private fun ImpedancePlot(points: List<ImpedancePoint>, summary: ImpedanceSummary?, modifier: Modifier) {
    var cursor by remember { mutableStateOf<Float?>(null) }
    val u = plotUnit()
    val textPaint = remember(u) {
        Paint().apply {
            isAntiAlias = true
            textSize = 26 * u
            color = Palette.textDim.toArgb()
        }
    }
    val zColor = Palette.ch2
    val phColor = Palette.cursor
    Box(modifier.background(Palette.surface, RoundedCornerShape(12.dp)).padding(6.dp)) {
        val valid = points.filter { it.ohms != null }
        if (valid.size < 2) {
            Text("Measuring…", color = Palette.textDim, modifier = Modifier.align(Alignment.Center).padding(16.dp))
            return@Box
        }
        val fMin = points.minOf { it.freq }
        val fMax = points.maxOf { it.freq }
        val zLo = floor(log10(valid.minOf { it.ohms!! }.coerceAtLeast(1e-3)))
        val zHi = ceil(log10(valid.maxOf { it.ohms!! }.coerceAtLeast(1e-3))).let { if (it <= zLo) zLo + 1 else it }
        Canvas(
            Modifier.fillMaxSize().pointerInput(points, u) {
                detectTapGestures { o -> cursor = if (cursor != null && kotlin.math.abs(o.x - cursor!!) < 20 * u) null else o.x }
            },
        ) {
            val left = 64 * u
            val right = size.width - 56 * u
            val top = 8 * u
            val bottom = size.height - 30 * u
            val lx0 = log10(fMin)
            val lx1 = log10(fMax).let { if (it <= lx0) lx0 + 1 else it }
            fun x(f: Double) = (left + (log10(f) - lx0) / (lx1 - lx0) * (right - left)).toFloat()
            fun yz(z: Double) = (top + (zHi - log10(z.coerceAtLeast(1e-6))) / (zHi - zLo) * (bottom - top)).toFloat()
            fun yp(p: Double) = (top + (90.0 - p) / 180.0 * (bottom - top)).toFloat()
            val nc = drawContext.canvas.nativeCanvas

            var d = floor(lx0).toInt()
            while (d <= ceil(lx1).toInt()) {
                for (m in listOf(1.0, 2.0, 5.0)) {
                    val f = m * 10.0.pow(d)
                    if (f < fMin * 0.999 || f > fMax * 1.001) continue
                    val xx = x(f)
                    drawLine(if (m == 1.0) Palette.gridStrong else Palette.grid, Offset(xx, top), Offset(xx, bottom))
                    if (m == 1.0 || (lx1 - lx0) < 2.5) {
                        textPaint.textAlign = Paint.Align.CENTER
                        textPaint.color = Palette.textDim.toArgb()
                        nc.drawText(Units.format(f, "Hz", 2).replace(".0 ", " "), xx, size.height - 6 * u, textPaint)
                    }
                }
                d++
            }
            var e = zLo.toInt()
            while (e <= zHi.toInt()) {
                for (m in listOf(1.0, 2.0, 5.0)) {
                    val z = m * 10.0.pow(e)
                    if (log10(z) < zLo - 1e-9 || log10(z) > zHi + 1e-9) continue
                    val yy = yz(z)
                    drawLine(if (m == 1.0) Palette.gridStrong else Palette.grid, Offset(left, yy), Offset(right, yy))
                    if (m == 1.0 || zHi - zLo <= 2) {
                        textPaint.textAlign = Paint.Align.RIGHT
                        textPaint.color = zColor.toArgb()
                        // Clear of the frequency labels below the plot.
                        nc.drawText(Units.format(z, "Ω", 2).replace(".0 ", " "), left - 6 * u, (yy + 9 * u).coerceIn(top + 18 * u, bottom - 2 * u), textPaint)
                    }
                }
                e++
            }
            for (p in listOf(90.0, 45.0, 0.0, -45.0, -90.0)) {
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.color = phColor.toArgb()
                nc.drawText("${p.toInt()}°", right + 6 * u, (yp(p) + 9 * u).coerceIn(top + 18 * u, bottom - 2 * u), textPaint)
            }
            drawLine(phColor.copy(alpha = 0.35f), Offset(left, yp(0.0)), Offset(right, yp(0.0)))
            summary?.resonanceHz?.let { f0 ->
                if (f0 in fMin..fMax) drawLine(Palette.trigger, Offset(x(f0), top), Offset(x(f0), bottom), pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6 * u, 6 * u)))
            }

            fun curve(sel: (ImpedancePoint) -> Double?, y: (Double) -> Float, color: androidx.compose.ui.graphics.Color) {
                val path = Path()
                var pen = false
                for (pt in points) {
                    val v = sel(pt)
                    if (v == null) {
                        pen = false
                        continue
                    }
                    val xx = x(pt.freq)
                    val yy = y(v).coerceIn(top, bottom)
                    if (pen) path.lineTo(xx, yy) else path.moveTo(xx, yy)
                    pen = true
                }
                drawPath(path, color, style = Stroke(width = 2.5.dp.toPx()))
            }
            curve({ it.phaseDeg }, ::yp, phColor)
            curve({ it.ohms }, ::yz, zColor)

            cursor?.let { cx ->
                val f = 10.0.pow(lx0 + (cx - left) / (right - left) * (lx1 - lx0))
                val near = points.minByOrNull { kotlin.math.abs(log10(it.freq) - log10(f)) } ?: return@let
                val xx = x(near.freq)
                drawLine(Palette.cursor, Offset(xx, top), Offset(xx, bottom))
                val label = "${Units.format(near.freq, "Hz", 4)}  " + (near.ohms?.let { Units.format(it, "Ω", 3) } ?: "--") + "  " +
                    (near.phaseDeg?.let { "%.1f°".format(it) } ?: "--")
                textPaint.textAlign = if (xx > size.width / 2) Paint.Align.RIGHT else Paint.Align.LEFT
                textPaint.color = Palette.text.toArgb()
                nc.drawText(label, if (xx > size.width / 2) xx - 8 * u else xx + 8 * u, top + 24 * u, textPaint)
            }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(end = 60.dp, top = 4.dp)) {
            Text("|Z|", color = zColor, fontSize = 11.sp)
            Spacer(Modifier.width(8.dp))
            Text("phase", color = phColor, fontSize = 11.sp)
        }
    }
}
