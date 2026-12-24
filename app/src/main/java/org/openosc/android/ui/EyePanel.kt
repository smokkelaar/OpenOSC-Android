package org.openosc.android.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openosc.android.AppViewModel
import org.openosc.core.analysis.Eye
import org.openosc.core.analysis.EyeDiagram
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.ln

/** Heat colours for the eye's hit density, on a log scale. */
private fun heat(f: Double): Int {
    if (f <= 0) return 0xFF0B0F14.toInt()
    val x = f.coerceIn(0.0, 1.0)
    // dark blue → cyan → yellow → white
    val r: Double
    val g: Double
    val b: Double
    when {
        x < 0.33 -> { val t = x / 0.33; r = 0.05; g = 0.2 + 0.6 * t; b = 0.5 + 0.4 * t }
        x < 0.66 -> { val t = (x - 0.33) / 0.33; r = 0.05 + 0.95 * t; g = 0.8 + 0.15 * t; b = 0.9 - 0.7 * t }
        else -> { val t = (x - 0.66) / 0.34; r = 1.0; g = 0.95 + 0.05 * t; b = 0.2 + 0.8 * t }
    }
    return (0xFF shl 24) or ((r * 255).toInt() shl 16) or ((g * 255).toInt() shl 8) or (b * 255).toInt()
}

private fun eyeImage(e: Eye): ImageBitmap {
    val px = IntArray(e.width * e.height)
    val norm = ln(1.0 + e.maxHits.coerceAtLeast(1))
    for (i in px.indices) px[i] = heat(if (e.hits[i] == 0) 0.0 else ln(1.0 + e.hits[i]) / norm)
    return Bitmap.createBitmap(px, e.width, e.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Adds [b]'s hits to [a] when they share the geometry and bit rate (persistence). */
private fun accumulate(a: Eye?, b: Eye): Eye {
    if (a == null || a.width != b.width || a.height != b.height || abs(a.bitRate / b.bitRate - 1) > 0.01 ||
        abs(a.vMin - b.vMin) > 0.05 * (b.vMax - b.vMin) || abs(a.vMax - b.vMax) > 0.05 * (b.vMax - b.vMin)
    ) return b
    val hits = IntArray(a.hits.size) { a.hits[it] + b.hits[it] }
    return Eye(b.width, b.height, hits, a.vMin, a.vMax, b.bitRate, a.edges + b.edges, maxOf(a.jitterRms, b.jitterRms), maxOf(a.jitterPp, b.jitterPp), minOf(a.eyeHeight, b.eyeHeight), minOf(a.eyeWidth, b.eyeWidth), b.threshold)
}

/**
 * Eye diagram panel: stacks two-bit slices of a serial signal on a recovered clock, with the
 * eye height and width and the edge jitter.
 */
@Composable
fun EyePanel(vm: AppViewModel, p: ProcessedFrame?, onClose: () -> Unit) {
    var channel by rememberSaveable { mutableStateOf(1) }
    var rateText by rememberSaveable { mutableStateOf("") }
    var persist by rememberSaveable { mutableStateOf(true) }
    var eye by remember { mutableStateOf<Eye?>(null) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    val given = Units.parse(rateText)?.takeIf { it > 0 } ?: p?.decodedBaud

    LaunchedEffect(p, channel, given) {
        val t = p?.traces?.get(channel) ?: return@LaunchedEffect
        val next = withContext(Dispatchers.Default) { EyeDiagram.build(t.samples(), t.dt, given) }
        if (next == null) {
            if (!persist) eye = null
            return@LaunchedEffect
        }
        val merged = if (persist) accumulate(eye, next) else next
        eye = merged
        image = withContext(Dispatchers.Default) { eyeImage(merged) }
    }

    Panel("Eye diagram", onClose) {
        // The picture and its numbers first, so they stay in view in the short panel.
        Box(Modifier.fillMaxWidth().height(LocalScreen.current.chart(170.dp)).background(Palette.background, RoundedCornerShape(8.dp))) {
            val img = image
            Canvas(Modifier.fillMaxWidth().height(LocalScreen.current.chart(170.dp))) {
                if (img != null) {
                    drawImage(img, srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height), dstSize = IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Low)
                }
                // Bit boundaries at 0.5 and 1.5 bits (a quarter and three quarters across).
                for (f in listOf(0.25f, 0.5f, 0.75f)) drawLine(Palette.grid, Offset(size.width * f, 0f), Offset(size.width * f, size.height))
            }
            if (img == null) Text("Needs a few edges of a digital signal on CH$channel.", color = Palette.textDim, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
        }
        eye?.let { e ->
            val ui = 1 / e.bitRate
            val swing = e.vMax - e.vMin
            Text(
                "${Units.format(e.bitRate, "bit/s", 4)}   eye height ${Units.format(e.eyeHeight.coerceAtLeast(0.0), "V", 3)} (${"%.0f".format(e.eyeHeight.coerceAtLeast(0.0) / (swing / 1.2) * 100)} %)   " +
                    "width ${"%.0f".format(e.eyeWidth / ui * 100)} % of a bit",
                color = Palette.text,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
            Text(
                "jitter ${Units.format(e.jitterRms, "s", 3)} rms, ${Units.format(e.jitterPp, "s", 3)} p-p (${"%.1f".format(e.jitterPp / ui * 100)} % of a bit)   ${e.edges} edges",
                color = Palette.textDim,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
        ChoiceRow("Channel", listOf(1, 2), channel, { "CH$it" }, Palette.channel(channel)) {
            channel = it
            eye = null
            image = null
        }
        OutlinedTextField(
            value = rateText,
            onValueChange = {
                rateText = it
                eye = null
            },
            label = { Text("Bit rate, e.g. 115.2k (empty: from the decoder or the shortest pulse)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        SwitchRow("Accumulate frames (persistence)", persist) {
            persist = it
            eye = null
        }
    }
}
