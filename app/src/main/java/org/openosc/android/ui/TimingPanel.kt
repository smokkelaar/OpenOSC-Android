package org.openosc.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openosc.android.AppViewModel
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.analysis.Timing
import org.openosc.core.scope.Units

private enum class TimingPlot(val label: String) { FREQUENCY("Frequency over time"), TIE("TIE per edge"), SPECTRUM("TIE spectrum") }

/**
 * Timing and jitter of a clock: period, cycle-to-cycle and TIE jitter from every rising edge of
 * the record, what modulates the clock (from the TIE's spectrum) and the frequency over time.
 */
@Composable
internal fun TimingPanel(vm: AppViewModel, p: ProcessedFrame?, stopped: Boolean, onClose: () -> Unit) {
    var channel by rememberSaveable { mutableIntStateOf(1) }
    var plot by rememberSaveable { mutableStateOf(TimingPlot.FREQUENCY) }
    var result by remember { mutableStateOf<Timing.Result?>(null) }
    var computed by remember { mutableStateOf(false) }
    var saveNote by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { saveNote = it }
    val trace = p?.traces?.get(channel)
    val engine by vm.engine.collectAsState()
    val connection by vm.connection.collectAsState()
    val demo = (connection as? org.openosc.android.Connection.Connected)?.demo == true
    var demoClock by remember { mutableStateOf<String?>(null) }
    val processing by vm.processing.collectAsState()
    var refText by rememberSaveable { mutableStateOf("") }
    var calNote by remember { mutableStateOf<String?>(null) }
    DisposableEffect(engine) { onDispose { if (demoClock != null) engine?.command("DEMO:CLOCK OFF") } }

    LaunchedEffect(p, channel) {
        val t = p?.traces?.get(channel)
        result = if (t == null) null else withContext(Dispatchers.Default) { Timing.analyze(t.samples(), t.t0, t.dt) }
        computed = true
    }

    Panel("Timing and jitter", onClose) {
        val r = result
        if (r == null) {
            Text(
                if (!computed) "Measuring…" else "Needs at least eight rising edges of a clock or other repeating signal on CH$channel.",
                color = Palette.textDim, fontSize = 12.sp,
            )
        } else {
            Text(r.summary, color = Palette.text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.testTag("timing-summary"))
            TimingChart(r, plot, Modifier.fillMaxWidth().height(LocalScreen.current.chart(130.dp)).padding(top = 4.dp))
            val lines = listOf(
                "Frequency" to "${Units.format(r.frequency, "Hz", 8)} ±%.2g ppm  (%d edges)".format(r.frequencySigma / r.frequency * 1e6, r.edges.size),
                "Period jitter" to "${Units.format(r.periodRms, "s", 3)} rms, ${Units.format(r.periodPkPk, "s", 3)} pk-pk",
                "Cycle to cycle" to "${Units.format(r.c2cRms, "s", 3)} rms, ${Units.format(r.c2cMax, "s", 3)} max",
                "TIE" to "${Units.format(r.tieRms, "s", 3)} rms, ${Units.format(r.tiePkPk, "s", 3)} pk-pk",
                "Frequency swing" to "%.3f %% pk-pk (over %d periods)".format(r.deviationPct, r.smoothing),
                "Main component" to (r.main?.let { "${Units.format(it.frequency, "Hz", 4)}, TIE ±${Units.format(it.amplitude, "s", 3)}" } ?: "none"),
                "Scope's limit" to "${Units.format(r.floor, "s", 2)} per edge",
            )
            Column(Modifier.padding(top = 4.dp)) {
                for ((label, value) in lines) {
                    androidx.compose.foundation.layout.Row {
                        Text(label, color = Palette.textDim, fontSize = 12.sp, modifier = Modifier.padding(end = 8.dp).fillMaxWidth(0.34f))
                        Text(value, color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            }
        }
        ChoiceRow(null, TimingPlot.entries.toList(), plot, { it.label }) { plot = it }
        if (demo) {
            val names = mapOf("SSC" to "Spread-spectrum", "PJ" to "Periodic jitter", "CLEAN" to "Clean")
            ChoiceRow("Demo 1 MHz clock on CH1", names.keys.toList(), demoClock ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoClock = m
                engine?.let { e ->
                    e.command("DEMO:CLOCK $m")
                    // About 12 ns per sample and 200 µs of record; one capture to time every edge.
                    e.setChannelScale(1, 1.0)
                    e.setChannelOffset(1, -1.5)
                    e.setTimeScale(10e-6)
                    e.setTriggerSource(1)
                    e.setTriggerLevel(1.65)
                    e.single()
                }
                channel = 1
            }
        }
        ChoiceRow("Channel", listOf(1, 2), channel, { "CH$it" }, if (channel == 1) Palette.ch1 else Palette.ch2) { channel = it }
        if (!stopped || trace?.max != null) {
            Text(
                "Stop the scope (or take a single capture): the phone then times every edge of the whole record, up to 64K points, instead of what is on screen.",
                color = Palette.textDim, fontSize = 12.sp,
            )
        }
        r?.let { res ->
            SmallButton("Export edges as CSV") {
                val sb = StringBuilder("n,edge_s,period_s,tie_s\n")
                for (i in res.edges.indices) {
                    val period = if (i + 1 < res.edges.size) (res.edges[i + 1] - res.edges[i]).toString() else ""
                    sb.append(i + 1).append(',').append(res.edges[i]).append(',').append(period).append(',').append(res.tie[i]).append('\n')
                }
                saveCsv("openosc-timing-${stamp()}.csv", sb.toString().toByteArray())
            }
            saveNote?.let { Text(it, color = Palette.textDim, fontSize = 11.sp) }
        }
        SectionTitle("Calibrate the time base")
        Text(
            "Feed a known clock to the channel (a 10 MHz GPS or rubidium reference, a TCXO, a GPS module's 1 PPS), take a single " +
                "capture and enter its frequency. Every time and frequency is then corrected for the meter's crystal, which matters " +
                "for the ppm of the oscillator check.",
            color = Palette.textDim, fontSize = 12.sp,
        )
        OutlinedTextField(
            value = refText,
            onValueChange = { refText = it },
            label = { Text("Reference frequency, e.g. 10M") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
            ActionButton("Calibrate", Palette.ok) {
                val ref = Units.parse(refText)?.takeIf { it > 0 }
                val res = result
                calNote = when {
                    ref == null -> "Enter the reference's frequency first."
                    res == null -> "No clock measured on CH$channel yet."
                    kotlin.math.abs(res.frequency / ref - 1) > 2e-3 -> "CH$channel measures ${Units.format(res.frequency, "Hz", 6)}, too far from ${Units.format(ref, "Hz", 6)} to be that reference."
                    else -> vm.calibrateTimebase(res.frequency, ref)?.let {
                        "Correction set to %+.2f ppm (this capture's uncertainty ±%.2g ppm).".format(it, res.frequencySigma / res.frequency * 1e6)
                    } ?: "The correction would be over 2000 ppm: not saved."
                }
            }
            if (processing.timebasePpm != 0.0) {
                SmallButton("Reset") {
                    vm.updateProcessing { it.copy(timebasePpm = 0.0) }
                    calNote = "Correction removed."
                }
            }
        }
        Text(
            if (processing.timebasePpm == 0.0) "No correction: the meter's own crystal." else "Correction now: %+.2f ppm.".format(processing.timebasePpm),
            color = Palette.textDim, fontSize = 12.sp,
        )
        calNote?.let { Text(it, color = Palette.text, fontSize = 12.sp) }
        Text(
            "Period jitter: how much single periods differ. Cycle to cycle: between neighbouring periods. TIE: each edge against an " +
                "ideal clock fitted to all of them; its spectrum shows what modulates the clock.",
            color = Palette.textDim, fontSize = 11.sp,
        )
    }
}

@Composable
private fun TimingChart(r: Timing.Result, plot: TimingPlot, modifier: Modifier) {
    // x, y and the axis texts for each view.
    val (xs, ys) = remember(r, plot) {
        when (plot) {
            TimingPlot.FREQUENCY -> r.trackT to r.trackPpm
            TimingPlot.TIE -> r.edges to r.tie
            TimingPlot.SPECTRUM -> {
                val n = r.spectrum.size
                DoubleArray(n) { it * r.binHz } to r.spectrum
            }
        }
    }
    if (xs.size < 2) return
    val yUnit = when (plot) {
        TimingPlot.FREQUENCY -> "ppm"
        else -> "s"
    }
    val lo = if (plot == TimingPlot.SPECTRUM) 0.0 else ys.min()
    val hi = ys.max()
    Box(modifier.background(Palette.surface, RoundedCornerShape(10.dp)).padding(6.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val x0 = xs.first()
            val x1 = xs.last().let { if (it > x0) it else x0 + 1e-12 }
            val span = (hi - lo).let { if (it <= 0) maxOf(kotlin.math.abs(hi), 1e-12) else it }
            val y0 = lo - span * 0.08
            val y1 = hi + span * 0.08
            for (k in 1..3) {
                val y = size.height * k / 4f
                drawLine(Palette.grid, Offset(0f, y), Offset(size.width, y))
            }
            if (plot != TimingPlot.SPECTRUM && y0 < 0 && y1 > 0) {
                val y = size.height - ((0 - y0) / (y1 - y0)).toFloat() * size.height
                drawLine(Palette.textDim, Offset(0f, y), Offset(size.width, y))
            }
            fun px(x: Double) = ((x - x0) / (x1 - x0)).toFloat() * size.width
            fun py(y: Double) = size.height - ((y - y0) / (y1 - y0)).toFloat() * size.height
            // At most two points per pixel column: the min and the max of the column.
            val cols = size.width.toInt().coerceAtLeast(1)
            val path = Path()
            if (xs.size <= cols * 2) {
                for (i in xs.indices) if (i == 0) path.moveTo(px(xs[i]), py(ys[i])) else path.lineTo(px(xs[i]), py(ys[i]))
            } else {
                var i = 0
                var first = true
                for (c in 0 until cols) {
                    var mn = Double.MAX_VALUE
                    var mx = -Double.MAX_VALUE
                    while (i < xs.size && px(xs[i]) <= c + 1) {
                        mn = minOf(mn, ys[i])
                        mx = maxOf(mx, ys[i])
                        i++
                    }
                    if (mn > mx) continue
                    if (first) path.moveTo(c.toFloat(), py(mn)) else path.lineTo(c.toFloat(), py(mn))
                    path.lineTo(c.toFloat(), py(mx))
                    first = false
                }
            }
            drawPath(path, Palette.ok, style = Stroke(width = 1.5.dp.toPx()))
            if (plot == TimingPlot.SPECTRUM) {
                r.main?.let { m -> drawCircle(Palette.warn, 4.dp.toPx(), Offset(px(m.frequency), py(m.amplitude))) }
            }
        }
        fun label(v: Double) = if (yUnit == "ppm") "%+.0f ppm".format(v) else Units.format(v, yUnit, 3)
        Text(label(hi), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.TopStart))
        Text(label(lo), color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomStart))
        Text(
            when (plot) {
                TimingPlot.SPECTRUM -> "0 … ${Units.format(xs.last(), "Hz", 3)}"
                else -> Units.format(xs.last() - xs.first(), "s", 3)
            },
            color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd),
        )
    }
}
