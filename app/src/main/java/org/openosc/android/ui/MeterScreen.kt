@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.meter.SpeakMode
import org.openosc.core.dmm.MeterCsv
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dmm.MeterReading
import org.openosc.core.scope.Units

@Composable
fun MeterScreen(vm: AppViewModel) {
    val meter by vm.meter.collectAsState()
    val m = meter ?: return
    val mv by vm.assistant.view.collectAsState()
    val opts by vm.assistant.options.collectAsState()
    val log by vm.assistant.log.collectAsState()
    val captures by vm.assistant.captures.collectAsState()
    val error by m.error.collectAsState()
    var note by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { note = it }
    val context = androidx.compose.ui.platform.LocalContext.current
    fun shareCsv(name: String, text: String) {
        note = shareBytes(context, name, "text/csv", text.toByteArray())?.let { "Share failed: $it" }
    }

    DisposableEffect(m) {
        vm.meterNeeded(true)
        onDispose { vm.meterNeeded(false) }
    }

    val r: MeterReading? = mv.reading
    val fn = r?.function
    val unit = mv.unit

    val screen = LocalScreen.current
    val columns = screen.columns.coerceAtMost(2)

    // The reading and its trend; on a wide window they stay in view while the other column scrolls.
    val readingPane: @Composable () -> Unit = {
        ScreenHeader("Multimeter", vm)
        val parallel by vm.meterParallel.collectAsState()
        val safe by vm.safeConnect.collectAsState()
        val demo = (vm.connection.collectAsState().value as? org.openosc.android.Connection.Connected)?.demo == true
        if (!demo && (!parallel || safe)) {
            Column(
                Modifier.fillMaxWidth().background(Palette.warn.copy(alpha = 0.12f), RoundedCornerShape(12.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Multimeter is off", color = Palette.warn, fontWeight = FontWeight.SemiBold)
                Text(
                    if (safe) "The safe connection leaves the multimeter off. Turn the safe connection off on the connect screen to use it."
                    else "Reading the multimeter while the scope runs needs the meter's parallel mode (SYST:PAR ON), which powers up the DMM next to the scope. " +
                        "On a ZT703S powered from a phone this can restart the meter. If it does, share the log from Tools.",
                    color = Palette.text,
                    fontSize = 13.sp,
                )
                if (!safe) {
                    androidx.compose.material3.Button(onClick = {
                        vm.setMeterParallel(true)
                        vm.meterNeeded(true)
                    }) { Text("Turn on the multimeter") }
                }
            }
        } else if (!demo) {
            androidx.compose.material3.TextButton(onClick = { vm.setMeterParallel(false) }) { Text("Stop reading the multimeter") }
        }

        // The reading.
        Column(
            Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(14.dp)).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(fn?.label ?: "—", color = Palette.textDim, fontSize = 14.sp, modifier = Modifier.weight(1f))
                mv.conversion?.let { Tag(it, Palette.ok, Modifier.padding(end = 6.dp)) }
                if (mv.relative != null) Tag("REL ${Units.reading(mv.relative, unit, 4)}", Palette.accent)
                if (mv.hold) Tag("HOLD", Palette.warn, Modifier.padding(start = 6.dp))
                if (opts.logging) Tag("LOG ${log.size}", Palette.bad, Modifier.padding(start = 6.dp))
            }
            BigReading(
                mv.text(5),
                color = if (mv.hold) Palette.warn else Palette.ok,
            )
            // Converted: what the meter itself measures stays in view.
            if (mv.conversion != null && r != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (r.overload) "OL" else Units.format(r.value, fn?.unit ?: "", 5), color = Palette.textDim, fontFamily = FontFamily.Monospace, fontSize = 15.sp)
                    mv.tag?.let { Tag(it, if (it.startsWith("FAULT") || it == "LOOP OPEN") Palette.bad else Palette.warn) }
                }
            }
            val cv = r?.value
            if (fn == MeterFunction.CONT && cv != null) {
                val closed = cv <= opts.continuityOhms
                Text(if (closed) "Connected" else "Open", color = if (closed) Palette.ok else Palette.textDim)
            }
            error?.let { Text(it, color = Palette.bad, fontSize = 12.sp) }
        }
        val ohms = r?.value
        if (fn == MeterFunction.OHM && ohms != null && r?.overload != true && ohms > 0 && mv.conversion == null) ResistorCard(ohms)

        // Statistics and trend.
        mv.stats?.let { s ->
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatText("Min", Units.reading(s.min, unit, 5), clock(s.minAtMs))
                StatText("Max", Units.reading(s.max, unit, 5), clock(s.maxAtMs))
                StatText("Mean", Units.reading(s.mean, unit, 5))
                StatText("σ", Units.reading(s.stdDev, unit, 3))
                StatText("n", s.count.toString(), duration(s.elapsedMs))
            }
        }
        if (mv.trend.size >= 2) {
            var whole by rememberSaveable { mutableStateOf(false) }
            if (whole) LongTrendChart(mv.history, unit, Modifier.fillMaxWidth().height(if (screen.large) 220.dp else 140.dp))
            else TrendChart(mv.trend, unit, Modifier.fillMaxWidth().height(if (screen.large) 220.dp else 120.dp))
            FlowRow {
                Choice("Latest", !whole) { whole = false }
                Choice("Since reset", whole) { whole = true }
            }
        }

        FlowRow {
            ActionButton("AUTO") { m.autoRange() }
            ActionButton(if (mv.relative != null) "REL off" else "REL") { vm.assistant.toggleRelative() }
            ActionButton(if (mv.hold) "Release" else "HOLD", Palette.warn) { vm.assistant.toggleHold() }
            ActionButton("Reset stats") { vm.assistant.resetStats() }
            ActionButton("Float") { vm.requestPip(org.openosc.android.AppViewModel.PipContent.METER) }
        }

        SectionTitle("Function")
        FlowRow {
            for (f in MeterFunction.entries) Choice(f.label, f == fn, Palette.ok) { m.select(f) }
        }

        ConversionSection(vm, fn, mv)

        if (fn == MeterFunction.TEMP) {
            val tc by m.thermocouple.collectAsState()
            LaunchedEffect(m) { m.readThermocouple() }
            ChoiceRow("Thermocouple", listOf("K", "J", "T", "E", "N", "R", "S", "B"), tc ?: "K", { "Type $it" }, Palette.ok) { m.setThermocouple(it) }
        }

    }

    val toolsPane: @Composable () -> Unit = {
        SectionTitle("Hands-free")
        ChoiceRow("Speak the reading", SpeakMode.entries, opts.speak, { it.label }) { s -> vm.assistant.update { it.copy(speak = s) } }
        SwitchRow("Auto-capture settled readings (beep, vibrate and speak each test point)", opts.autoCapture) { v -> vm.assistant.update { it.copy(autoCapture = v) } }
        SwitchRow("Continuity alert on the phone (≤ ${opts.continuityOhms.toInt()} Ω)", opts.continuityAlert) { v -> vm.assistant.update { it.copy(continuityAlert = v) } }
        SwitchRow("Diode test sound: a tone on a short, a pip on a good junction", opts.diodeSound) { v -> vm.assistant.update { it.copy(diodeSound = v) } }
        SwitchRow("Vibrate", opts.vibrate) { v -> vm.assistant.update { it.copy(vibrate = v) } }
        val volumeKeys by vm.volumeKeys.collectAsState()
        SwitchRow("Volume keys or a Bluetooth shutter remote: up = HOLD, down = capture the reading", volumeKeys) { vm.setVolumeKeys(it) }

        if (opts.autoCapture || captures.isNotEmpty()) {
            // Sorted parts land here too, each with its verdict.
            SectionTitle("Captured test points (${captures.size})")
            captures.takeLast(30).forEachIndexed { i, c ->
                Text(
                    "${i + 1}.  ${Units.reading(c.value, c.unitText, 5)}   ${c.function?.label ?: ""}" +
                        (c.note.takeIf { it in setOf("PASS", "LOW", "HIGH") }?.let { "   $it" } ?: ""),
                    color = when (c.note) {
                        "PASS" -> Palette.ok
                        "LOW", "HIGH" -> Palette.bad
                        else -> Palette.text
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                )
            }
            FlowRow {
                if (captures.isNotEmpty()) {
                    ActionButton("Export CSV") { saveCsv("openosc-points-${stamp()}.csv", MeterCsv.toCsv(captures).toByteArray()) }
                    ActionButton("Share") { shareCsv("openosc-points-${stamp()}.csv", MeterCsv.toCsv(captures)) }
                    ActionButton("Clear", Palette.bad) { vm.assistant.clearCaptures() }
                }
            }
        }

        SortSection(vm, unit)

        EventSection(vm, unit)

        BatterySection(vm, fn)

        SectionTitle("Logger")
        SwitchRow("Log every reading with the phone's clock (keeps running on other tabs)", opts.logging) { v ->
            vm.assistant.update { it.copy(logging = v) }
            vm.meterNeeded(true)
        }
        Text("${log.size} readings" + (log.firstOrNull()?.let { " since ${java.text.DateFormat.getTimeInstance().format(java.util.Date(it.atMs))}" } ?: ""), color = Palette.textDim, fontSize = 13.sp)
        FlowRow {
            if (log.isNotEmpty()) {
                ActionButton("Export CSV") { saveCsv("openosc-dmm-${stamp()}.csv", MeterCsv.toCsv(log).toByteArray()) }
                ActionButton("Share") { shareCsv("openosc-dmm-${stamp()}.csv", MeterCsv.toCsv(log)) }
                ActionButton("Clear", Palette.bad) { vm.assistant.clearLog() }
            }
        }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }
    }

    AdaptivePanes(listOf(readingPane, toolsPane), columns, modifier = Modifier.background(Palette.background))
}

/** The reading as large as the column allows for ten characters ("-3.2985 mV"). */
@Composable
private fun BigReading(text: String, color: Color) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        // A monospace character is 0.6 em wide. In dp, so a large system font can't push it out.
        val size = with(LocalDensity.current) { (maxWidth / (maxOf(10, text.length) * 0.61f)).coerceIn(24.dp, 96.dp).toSp() }
        Text(text, color = color, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = size, lineHeight = size * 1.15f, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun StatText(label: String, value: String, below: String? = null) {
    Column {
        Text(label, color = Palette.textDim, fontSize = 11.sp)
        Text(value, color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
        below?.let { Text(it, color = Palette.textDim, fontFamily = FontFamily.Monospace, fontSize = 10.sp) }
    }
}

internal fun clock(atMs: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(atMs))

/** "12.3 s", "4:05" or "2:04:05". */
internal fun duration(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> "%.1f s".format(ms / 1000.0)
        s < 3600 -> "%d:%02d".format(s / 60, s % 60)
        else -> "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    }
}

/** A trend from seconds to days: the band spans the extremes in each stretch of time, the line is its mean. */
@Composable
fun LongTrendChart(columns: List<org.openosc.core.dmm.TrendColumn>, unit: String, modifier: Modifier = Modifier) {
    if (columns.isEmpty()) return
    val lo = columns.minOf { it.min }
    val hi = columns.maxOf { it.max }
    val t0 = columns.first().atMs
    val t1 = columns.last().endMs.coerceAtLeast(t0 + 1)
    Box(modifier.background(Palette.surface, RoundedCornerShape(10.dp)).padding(6.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val span = (hi - lo).let { if (it <= 0) maxOf(kotlin.math.abs(hi) * 1e-3, 1e-9) else it }
            val y0 = lo - span * 0.1
            fun y(v: Double) = size.height - ((v - y0) / (span * 1.2)).toFloat() * size.height
            fun x(t: Long) = (t - t0).toFloat() / (t1 - t0) * size.width
            for (k in 1..3) drawLine(Palette.grid, Offset(0f, size.height * k / 4f), Offset(size.width, size.height * k / 4f))
            val mean = Path()
            columns.forEachIndexed { i, c ->
                val px = x((c.atMs + c.endMs) / 2)
                if (c.max > c.min) drawLine(Palette.ok.copy(alpha = 0.35f), Offset(px, y(c.min)), Offset(px, y(c.max)), strokeWidth = maxOf(1.dp.toPx(), size.width / columns.size))
                if (i == 0) mean.moveTo(px, y(c.mean)) else mean.lineTo(px, y(c.mean))
            }
            drawPath(mean, Palette.ok, style = Stroke(width = 1.5.dp.toPx()))
        }
        Text(Units.reading(hi, unit, 5), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.TopStart))
        Text(Units.reading(lo, unit, 5), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomStart))
        Text("${clock(t0)} + ${duration(t1 - t0)}", color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd))
    }
}

@Composable
fun TrendChart(points: List<Pair<Long, Double>>, unit: String, modifier: Modifier = Modifier, limitLow: Double? = null, limitHigh: Double? = null) {
    val lo = minOf(points.minOf { it.second }, limitLow ?: Double.MAX_VALUE)
    val hi = maxOf(points.maxOf { it.second }, limitHigh ?: -Double.MAX_VALUE)
    Box(modifier.background(Palette.surface, RoundedCornerShape(10.dp)).padding(6.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val t0 = points.first().first
            val t1 = points.last().first.coerceAtLeast(t0 + 1)
            val span = (hi - lo).let { if (it <= 0) maxOf(kotlin.math.abs(hi) * 1e-3, 1e-9) else it }
            val y0 = lo - span * 0.1
            val y1 = hi + span * 0.1
            for (k in 1..3) {
                val y = size.height * k / 4f
                drawLine(Palette.grid, Offset(0f, y), Offset(size.width, y))
            }
            val path = Path()
            points.forEachIndexed { i, (t, v) ->
                val x = ((t - t0).toFloat() / (t1 - t0)) * size.width
                val y = size.height - ((v - y0) / (y1 - y0)).toFloat() * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, Palette.ok, style = Stroke(width = 2.dp.toPx()))
            for (lim in listOfNotNull(limitLow, limitHigh)) {
                val y = size.height - ((lim - y0) / (y1 - y0)).toFloat() * size.height
                drawLine(
                    Palette.bad, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.5.dp.toPx(),
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 5.dp.toPx())),
                )
            }
        }
        Text(Units.reading(hi, unit, 5), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.TopStart))
        Text(Units.reading(lo, unit, 5), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomStart))
        Text("${(points.last().first - points.first().first) / 1000} s", color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd))
    }
}


/**
 * The spread of a followed value as a histogram, with the mean and ±σ marked: jitter of a
 * period, the noise on a level, or two clusters where a signal switches between two states.
 */
@Composable
fun TrendHistogram(values: List<Double>, unit: String, modifier: Modifier = Modifier, bins: Int = 40) {
    if (values.size < 2) return
    val lo = values.min()
    val hi = values.max()
    val span = (hi - lo).takeIf { it > 0 } ?: maxOf(kotlin.math.abs(hi) * 1e-6, 1e-12)
    val counts = IntArray(bins)
    for (v in values) counts[((v - lo) / span * bins).toInt().coerceIn(0, bins - 1)]++
    val top = counts.max().coerceAtLeast(1)
    val mean = values.average()
    val sd = kotlin.math.sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
    Box(modifier.background(Palette.surface, RoundedCornerShape(10.dp)).padding(6.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val bw = size.width / bins
            for (i in 0 until bins) {
                val hgt = counts[i].toFloat() / top * size.height
                drawRect(Palette.accent, Offset(i * bw + 1f, size.height - hgt), androidx.compose.ui.geometry.Size(bw - 2f, hgt))
            }
            fun x(v: Double) = ((v - lo) / span * size.width).toFloat()
            drawLine(Palette.ok, Offset(x(mean), 0f), Offset(x(mean), size.height), strokeWidth = 2.dp.toPx())
            for (s in listOf(mean - sd, mean + sd)) {
                drawLine(
                    Palette.warn, Offset(x(s), 0f), Offset(x(s), size.height), strokeWidth = 1.dp.toPx(),
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                )
            }
        }
        Text(Units.format(lo, unit, 5), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomStart))
        Text(Units.format(hi, unit, 5), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd))
        Text("${values.size} values, ±σ dashed", color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.TopEnd))
    }
}
