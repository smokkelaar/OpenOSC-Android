@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.dsp.Measurement
import org.openosc.core.gen.Arb
import org.openosc.core.gen.ArbShape
import org.openosc.core.gen.GeneratorControl
import org.openosc.core.gen.SerialMessage
import org.openosc.core.gen.SerialParity
import org.openosc.core.scope.Units
import kotlin.math.roundToInt

private enum class ArbSource(val label: String) { LIBRARY("Library"), DRAW("Draw"), SCOPE("From the scope"), SERIAL("Serial message") }

/**
 * The arbitrary waveform designer: pick a shape, draw one with a finger, take a period of
 * what the scope shows or write a serial message, and play it on the generator (SOUR:ARB:DATA).
 */
@Composable
fun ArbEditor(vm: AppViewModel, g: GeneratorControl, model: String) {
    val n = Arb.maxPoints(model)
    var source by remember { mutableStateOf(ArbSource.LIBRARY) }
    var shape by remember { mutableStateOf(ArbShape.SINE_HARMONICS) }
    // The drawing: 128 handles, resampled to the generator's table size.
    var drawn by remember { mutableStateOf(FloatArray(128) { kotlin.math.sin(2 * Math.PI * it / 128).toFloat() }) }
    var scopeChannel by remember { mutableStateOf(1) }
    var onePeriod by remember { mutableStateOf(true) }
    var freqText by remember { mutableStateOf("1k") }
    var captured by remember { mutableStateOf<FloatArray?>(null) }
    var serialText by remember { mutableStateOf("Hello\\r\\n") }
    var baud by remember { mutableStateOf(9600) }
    var parity by remember { mutableStateOf(SerialParity.NONE) }
    var inverted by remember { mutableStateOf(false) }
    val message by g.arbMessage.collectAsState()

    val serial = remember(serialText, baud, parity, inverted, n) {
        SerialMessage.bytes(serialText)?.let { SerialMessage.table(it, baud, n, Arb.minPoints(model), parity, inverted = inverted) }
    }
    val table: FloatArray = when (source) {
        ArbSource.LIBRARY -> remember(shape, n) { Arb.shape(shape, n) }
        ArbSource.DRAW -> Arb.resample(drawn, n)
        ArbSource.SCOPE -> captured?.let { Arb.resample(it, n) } ?: FloatArray(n)
        ArbSource.SERIAL -> serial?.levels ?: FloatArray(0)
    }

    Column {
        ChoiceRow(null, ArbSource.entries, source, { it.label }) { source = it }
        when (source) {
            ArbSource.LIBRARY -> FlowRow {
                for (s in ArbShape.entries) Choice(s.label, s == shape) { shape = s }
            }
            ArbSource.DRAW -> Text("Drag over the preview to draw one period. Tap Smooth to round it off.", color = Palette.textDim, fontSize = 12.sp)
            ArbSource.SCOPE -> {
                ChoiceRow("Channel", listOf(1, 2), scopeChannel, { "CH$it" }, Palette.channel(scopeChannel)) { scopeChannel = it }
                SwitchRow("One period only (by the measured frequency)", onePeriod) { onePeriod = it }
                FlowRow {
                    ActionButton("Take from the scope") {
                        val p = vm.frozen.value ?: vm.processed.value
                        val t = p?.traces?.get(scopeChannel)
                        if (p != null && t != null) {
                            val period = p.measurements[scopeChannel]?.get(Measurement.PERIOD)
                            val v = t.samples()
                            captured = if (onePeriod) Arb.onePeriod(v, t.dt, period) else v
                        }
                    }
                }
                Text(
                    captured?.let { "Captured ${it.size} samples; played back as $n points." } ?: "Record any signal with the scope and play it back with the generator.",
                    color = Palette.textDim,
                    fontSize = 12.sp,
                )
            }
            ArbSource.SERIAL -> {
                OutlinedTextField(
                    value = serialText,
                    onValueChange = { serialText = it },
                    label = { Text("Message") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("serial-message"),
                )
                ChoiceRow("Baud", listOf(1200, 2400, 4800, 9600, 19200, 38400, 57600, 115200), baud, { "$it" }) { baud = it }
                ChoiceRow("Parity", SerialParity.entries, parity, { it.label }) { parity = it }
                SwitchRow("Inverted (idle low)", inverted) { inverted = it }
                Text(
                    if (serial == null) {
                        "Not a message that fits: use up to ${SerialMessage.maxBytes(n, parity)} characters or bytes, and \\xNN with two hex digits for a byte."
                    } else {
                        "8 data bits, 1 stop bit, repeated with a pause. \\r, \\n, \\t, \\\\ and \\xNN work too. The high level is the generator's: measure it before you connect a chip."
                    },
                    color = if (serial == null) Palette.warn else Palette.textDim,
                    fontSize = 12.sp,
                )
            }
        }

        // Preview, and the drawing surface in Draw mode.
        Canvas(
            Modifier.fillMaxWidth().height(LocalScreen.current.chart(150.dp)).background(Palette.surfaceHigh, RoundedCornerShape(8.dp))
                .pointerInput(source) {
                    if (source != ArbSource.DRAW) return@pointerInput
                    var last: Offset? = null
                    fun paint(o: Offset) {
                        val a = drawn.copyOf()
                        val from = last ?: o
                        val steps = 1 + (kotlin.math.abs(o.x - from.x) / size.width * a.size).roundToInt()
                        for (k in 0..steps) {
                            val f = k.toFloat() / steps
                            val x = from.x + (o.x - from.x) * f
                            val y = from.y + (o.y - from.y) * f
                            val i = (x / size.width * a.size).toInt().coerceIn(0, a.size - 1)
                            a[i] = (1f - 2f * y / size.height).coerceIn(-1f, 1f)
                        }
                        last = o
                        drawn = a
                    }
                    detectDragGestures(
                        onDragStart = { o -> last = null; paint(o) },
                        onDragEnd = { last = null },
                        onDrag = { change, _ -> paint(change.position) },
                    )
                }
                .pointerInput(source) {
                    if (source != ArbSource.DRAW) return@pointerInput
                    detectTapGestures { o ->
                        val a = drawn.copyOf()
                        val i = (o.x / size.width * a.size).toInt().coerceIn(0, a.size - 1)
                        a[i] = (1f - 2f * o.y / size.height).coerceIn(-1f, 1f)
                        drawn = a
                    }
                },
        ) {
            drawLine(Palette.grid, Offset(0f, size.height / 2), Offset(size.width, size.height / 2))
            if (table.isEmpty()) return@Canvas
            var lo = table.min()
            var hi = table.max()
            if (source == ArbSource.DRAW) {
                lo = -1f
                hi = 1f
            }
            val span = (hi - lo).takeIf { it > 0 } ?: 1f
            val path = Path()
            table.forEachIndexed { i, v ->
                val x = i.toFloat() / (table.size - 1).coerceAtLeast(1) * size.width
                val y = size.height - (v - lo) / span * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, Palette.accent, style = Stroke(width = 2.dp.toPx()))
        }
        if (source == ArbSource.DRAW) {
            FlowRow {
                SmallButton("Smooth") {
                    val a = drawn
                    drawn = FloatArray(a.size) { i -> (a[(i - 1 + a.size) % a.size] + 2 * a[i] + a[(i + 1) % a.size]) / 4f }
                }
                Spacer(Modifier.width(6.dp))
                SmallButton("Flat") { drawn = FloatArray(drawn.size) }
                Spacer(Modifier.width(6.dp))
                SmallButton("Invert") { drawn = FloatArray(drawn.size) { -drawn[it] } }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (source != ArbSource.SERIAL) OutlinedTextField(
                value = freqText,
                onValueChange = { freqText = it },
                label = { Text("Repetition frequency") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            ActionButton("Load and play", Palette.ok) {
                val f = if (source == ArbSource.SERIAL) serial?.frequency else Units.parse(freqText)
                if (f != null && f > 0) g.loadArb(Arb.toCodes(table), f)
            }
        }
        Text(
            if (source == ArbSource.SERIAL) {
                serial?.let { "${table.size} points, ${Units.format(it.frequency, "Hz", 3)} repetition." } ?: ""
            } else {
                "$n points, full range 0–4095. On the ZT703S the DAC repeats up to about ${Units.format(6.25e6 / n, "Hz", 3)} at this length."
            },
            color = Palette.textDim,
            fontSize = 12.sp,
        )
        message?.let { Text(it, color = if (it.startsWith("Not")) Palette.bad else Palette.text, fontSize = 12.sp) }
    }
}
