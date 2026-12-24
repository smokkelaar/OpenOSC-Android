@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import org.openosc.android.AppViewModel
import org.openosc.core.bode.BodeAnalysis
import org.openosc.core.bode.BodePoint
import org.openosc.core.bode.BodeSetupRow
import org.openosc.core.bode.BodeSummary
import org.openosc.core.scope.Units

private val PhaseColor = Color(0xFFBA68C8)

@Composable
fun BodeScreen(vm: AppViewModel) {
    val bodeCtl by vm.bode.collectAsState()
    val b = bodeCtl ?: return
    val engine by vm.engine.collectAsState()
    val info = collectOrNull(engine?.info)
    val status by b.status.collectAsState()
    val data by b.data.collectAsState()
    val setup by b.setup.collectAsState()
    val message by b.message.collectAsState()
    var note by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { note = it }
    val context = androidx.compose.ui.platform.LocalContext.current
    val supported = info == null || "BODE" in info.dataKinds
    val control = info == null || "BODECTL" in info.dataKinds
    // The meter's own sweep when the firmware has one; the phone can always drive a sweep itself.
    var source by rememberSaveable { mutableStateOf("METER") }
    val useMeter = supported && source == "METER"

    DisposableEffect(b, useMeter) {
        if (useMeter) b.start()
        onDispose { b.stop() }
    }

    val points = data?.points.orEmpty()
    val summary = remember(points) { BodeAnalysis.analyze(points) }

    val header: @Composable () -> Unit = {
        ScreenHeader("Bode / frequency response", vm)
        if (supported) {
            ChoiceRow(null, listOf("METER", "PHONE"), if (useMeter) "METER" else "PHONE", { if (it == "METER") "Meter sweep" else "Phone sweep · impedance" }) { source = it }
        } else {
            Text(
                "This firmware has no Bode sweep of its own, so the phone runs it: it steps the generator and measures both channels at every frequency.",
                color = Palette.textDim,
                fontSize = 12.sp,
            )
        }
    }
    if (!useMeter) {
        PhoneSweepPanel(vm, header)
        return
    }

    val plotPane: @Composable () -> Unit = {
        header()
        Text(
            "Generator into the circuit and CH1, circuit output to CH2. The meter sweeps and measures; the phone plots and analyses the result.",
            color = Palette.textDim,
            fontSize = 12.sp,
        )
        if (control) {
            FlowRow {
                ActionButton("Open") { b.action("OPEN") }
                ActionButton("Run", Palette.ok) { b.run() }
                ActionButton("Stop", Palette.bad) { b.action("STOP") }
                ActionButton("Close") { b.action("EXIT") }
            }
        }
        status?.let { st ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tag(st.state, if (st.running) Palette.ok else Palette.accent)
                Text("  ${st.measured} of ${st.points} points · sweep ${st.sweep}", color = Palette.text, fontSize = 13.sp)
            }
            if (st.running && st.points > 0) LinearProgressIndicator(progress = { st.measured.toFloat() / st.points }, modifier = Modifier.fillMaxWidth())
        }
        message?.let { Text(it, color = Palette.warn, fontSize = 12.sp) }

        BodePlot(points, summary, Modifier.fillMaxWidth().height(bodePlotHeight()))
    }

    val setupPane: @Composable () -> Unit = {
        summary?.let { SummaryCard(it) }

        if (control && setup.isNotEmpty()) {
            SectionTitle("Sweep setup (on the meter)")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (row in setup) {
                    if (row.number != null) SetupNumber(row) { b.setNumber(row.key, it) }
                    else SetupDropdown(row) { b.setRow(row.key, it) }
                }
            }
            if (status?.running == true) Text("Stop the sweep to change the setup.", color = Palette.textDim, fontSize = 12.sp)
        }
        FlowRow {
            if (points.isNotEmpty()) ActionButton("Export CSV") { saveCsv("openosc-bode-${stamp()}.csv", BodeAnalysis.toCsv(points).toByteArray()) }
            if (points.isNotEmpty()) ActionButton("Share") {
                note = shareBytes(context, "openosc-bode-${stamp()}.csv", "text/csv", BodeAnalysis.toCsv(points).toByteArray())?.let { "Share failed: $it" }
            }
            if (control) ActionButton("Reload setup") { b.loadSetup() }
        }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }
    }
    AdaptivePanes(listOf(plotPane, setupPane), bodeColumns(), BODE_WEIGHTS, modifier = Modifier.background(Palette.background))
}

/** A frequency plot wants width: the settings go beside it only on a window that is wider than high. */
@Composable
internal fun bodeColumns(): Int = LocalScreen.current.let { if (it.landscape) it.columns.coerceAtMost(2) else 1 }

internal val BODE_WEIGHTS = listOf(1.7f, 1f)

@Composable
internal fun bodePlotHeight(): Dp {
    val screen = LocalScreen.current
    return if (screen.large || screen.short) (screen.height * 0.55f).coerceIn(200.dp, 640.dp) else 300.dp
}

@Composable
private fun SetupDropdown(row: BodeSetupRow, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Column {
                Text(row.label, fontSize = 10.sp, color = Palette.textDim)
                Text(row.options.getOrNull(row.index) ?: "—", fontSize = 13.sp)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            row.options.forEachIndexed { i, name ->
                DropdownMenuItem(text = { Text(name, color = if (i == row.index) Palette.accent else Palette.text) }, onClick = {
                    open = false
                    onSelect(i)
                })
            }
        }
    }
}

/** A number row of the setup (the Custom drive's DAC codes), typed in a dialog within the row's range. */
@Composable
private fun SetupNumber(row: BodeSetupRow, onSet: (Int) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var text by remember(row.number) { mutableStateOf(row.number?.toString() ?: "") }
    OutlinedButton(onClick = { editing = true }) {
        Column {
            Text(row.label, fontSize = 10.sp, color = Palette.textDim)
            Text(row.number?.toString() ?: "—", fontSize = 13.sp)
        }
    }
    if (editing) {
        val value = text.trim().toIntOrNull()
        val ok = value != null && value in row.min..row.max
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(row.label) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit).take(4) },
                    label = { Text("${row.min} to ${row.max}") },
                    singleLine = true,
                    isError = !ok,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                TextButton(enabled = ok, onClick = {
                    editing = false
                    if (value != null) onSet(value)
                }) { Text("Set") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun SummaryCard(s: BodeSummary) {
    Column(Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(12.dp)).padding(12.dp)) {
        Text("Analysis: ${s.kind.label}" + (s.order?.let { ", order $it" } ?: ""), color = Palette.text, fontSize = 15.sp)
        val lines = listOfNotNull(
            "Peak ${"%.2f".format(s.peakDb)} dB at ${Units.format(s.peakHz, "Hz", 4)}",
            s.lowCornerHz?.let { "Lower −3 dB corner ${Units.format(it, "Hz", 4)}" },
            s.highCornerHz?.let { "Upper −3 dB corner ${Units.format(it, "Hz", 4)}" },
            s.lowCornerHz?.let { lo -> s.highCornerHz?.let { hi -> "Bandwidth ${Units.format(hi - lo, "Hz", 4)}" } },
            s.slopeDbPerDecade?.let { "Roll-off ${"%.1f".format(it)} dB/decade" },
            s.timeConstant?.let { "Single pole: RC = ${Units.format(it, "s", 3)}" },
            s.unityGainHz?.let { "0 dB crossing ${Units.format(it, "Hz", 4)}" },
            s.phaseMarginDeg?.let { "Phase margin ${"%.0f".format(it)}°" },
        )
        for (l in lines) Text(l, color = Palette.textDim, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
    }
}

/** The frequency plots' unit: their labels are 26 units, which is 10 dp on a phone and larger on a tablet. */
@Composable
internal fun plotUnit(): Float = LocalDensity.current.density / 2.6f * LocalScreen.current.plotText

@Composable
internal fun BodePlot(points: List<BodePoint>, summary: BodeSummary?, modifier: Modifier, emptyText: String = "No sweep data yet. Press Run, or start a sweep on the meter.") {
    var cursor by remember { mutableStateOf<Float?>(null) }
    val u = plotUnit()
    val textPaint = remember(u) {
        Paint().apply {
            isAntiAlias = true
            textSize = 26 * u
            color = Palette.textDim.toArgb()
        }
    }
    Box(modifier.background(Palette.surface, RoundedCornerShape(12.dp)).padding(6.dp)) {
        if (points.size < 2) {
            Text(emptyText, color = Palette.textDim, modifier = Modifier.align(Alignment.Center).padding(16.dp))
            return@Box
        }
        val fMin = points.minOf { it.freq }
        val fMax = points.maxOf { it.freq }
        val gains = points.mapNotNull { it.gainDb }
        val gTop = if (gains.isEmpty()) 10.0 else ceil(gains.max() / 10) * 10
        val gBot = if (gains.isEmpty()) -60.0 else (floor(gains.min() / 10) * 10).coerceAtLeast(gTop - 120).let { if (it >= gTop) gTop - 20 else it }
        val phases = points.mapNotNull { it.phaseDeg }
        val pTop = if (phases.isEmpty()) 90.0 else (ceil(phases.max() / 45) * 45).coerceAtLeast(0.0)
        val pBot = if (phases.isEmpty()) -180.0 else (floor(phases.min() / 45) * 45).let { if (it >= pTop) pTop - 90 else it }
        Canvas(
            Modifier.fillMaxSize().pointerInput(points, u) {
                detectTapGestures { o -> cursor = if (cursor != null && kotlin.math.abs(o.x - cursor!!) < 20 * u) null else o.x }
            },
        ) {
            val left = 56 * u
            val right = size.width - 56 * u
            val top = 8 * u
            val bottom = size.height - 30 * u
            val lx0 = log10(fMin)
            val lx1 = log10(fMax).let { if (it <= lx0) lx0 + 1 else it }
            fun x(f: Double) = (left + (log10(f) - lx0) / (lx1 - lx0) * (right - left)).toFloat()
            fun yg(g: Double) = (top + (gTop - g) / (gTop - gBot) * (bottom - top)).toFloat()
            fun yp(p: Double) = (top + (pTop - p) / (pTop - pBot) * (bottom - top)).toFloat()
            val nc = drawContext.canvas.nativeCanvas

            // Decades and their 2/5 lines.
            var d = floor(lx0).toInt()
            while (d <= ceil(lx1).toInt()) {
                for (m in listOf(1.0, 2.0, 5.0)) {
                    val f = m * 10.0.pow(d)
                    if (f < fMin * 0.999 || f > fMax * 1.001) continue
                    val xx = x(f)
                    drawLine(if (m == 1.0) Palette.gridStrong else Palette.grid, Offset(xx, top), Offset(xx, bottom))
                    if (m == 1.0 || (lx1 - lx0) < 2.5) {
                        textPaint.textAlign = Paint.Align.CENTER
                        nc.drawText(Units.format(f, "Hz", 2).replace(".0 ", " "), xx, size.height - 6 * u, textPaint)
                    }
                }
                d++
            }
            // Gain grid every 10 dB (labels left), phase labels right.
            var g = gTop
            while (g >= gBot - 1e-9) {
                val yy = yg(g)
                drawLine(Palette.grid, Offset(left, yy), Offset(right, yy))
                textPaint.textAlign = Paint.Align.RIGHT
                textPaint.color = Palette.ch1.toArgb()
                nc.drawText("${g.toInt()}", left - 6 * u, (yy + 9 * u).coerceIn(top + 18 * u, bottom - 2 * u), textPaint)
                g -= if (gTop - gBot > 60) 20.0 else 10.0
            }
            var p = pTop
            // No phase axis for a level-only sweep (the microphone).
            while (phases.isNotEmpty() && p >= pBot - 1e-9) {
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.color = PhaseColor.toArgb()
                nc.drawText("${p.toInt()}°", right + 6 * u, (yp(p) + 9 * u).coerceIn(top + 18 * u, bottom - 2 * u), textPaint)
                p -= if (pTop - pBot > 180) 90.0 else 45.0
            }
            textPaint.color = Palette.textDim.toArgb()

            // −3 dB reference and corners.
            if (summary != null) {
                val y3 = yg(summary.peakDb - 3)
                drawLine(Palette.textDim, Offset(left, y3), Offset(right, y3), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8 * u, 8 * u)))
                for (fc in listOfNotNull(summary.lowCornerHz, summary.highCornerHz)) {
                    val xx = x(fc)
                    drawLine(Palette.trigger, Offset(xx, top), Offset(xx, bottom), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6 * u, 6 * u)))
                }
            }

            fun curve(sel: (BodePoint) -> Double?, y: (Double) -> Float, color: Color) {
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
            curve({ it.phaseDeg }, ::yp, PhaseColor)
            curve({ it.gainDb }, ::yg, Palette.ch1)

            cursor?.let { cx ->
                val f = 10.0.pow(lx0 + (cx - left) / (right - left) * (lx1 - lx0))
                val near = points.minByOrNull { kotlin.math.abs(log10(it.freq) - log10(f)) } ?: return@let
                val xx = x(near.freq)
                drawLine(Palette.cursor, Offset(xx, top), Offset(xx, bottom))
                val label = "${Units.format(near.freq, "Hz", 4)}  " +
                    (near.gainDb?.let { "%.2f dB".format(it) } ?: "--") + "  " + (near.phaseDeg?.let { "%.1f°".format(it) } ?: "--")
                textPaint.textAlign = if (xx > size.width / 2) Paint.Align.RIGHT else Paint.Align.LEFT
                textPaint.color = Palette.text.toArgb()
                nc.drawText(label, if (xx > size.width / 2) xx - 8 * u else xx + 8 * u, top + 24 * u, textPaint)
                textPaint.color = Palette.textDim.toArgb()
            }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(end = 60.dp, top = 4.dp)) {
            Text("gain dB", color = Palette.ch1, fontSize = 11.sp)
            if (phases.isNotEmpty()) {
                androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                Text("phase", color = PhaseColor, fontSize = 11.sp)
            }
        }
    }
}
