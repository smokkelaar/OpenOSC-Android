package org.openosc.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.model.ScopeSettings
import org.openosc.core.scope.Units

/**
 * XY mode: CH1 drives the horizontal axis and CH2 the vertical one (Lissajous figures,
 * component curves, phase between two signals). 8 × 8 divisions at each channel's V/div.
 */
@Composable
fun XyView(processed: ProcessedFrame?, settings: ScopeSettings?, modifier: Modifier = Modifier) {
    Box(modifier.background(Palette.background), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxHeight().aspectRatio(1f).padding(4.dp)) {
            val w = size.width
            val h = size.height
            for (k in 0..8) {
                val strong = k == 4
                val c = if (strong) Palette.gridStrong else Palette.grid
                drawLine(c, Offset(w * k / 8f, 0f), Offset(w * k / 8f, h))
                drawLine(c, Offset(0f, h * k / 8f), Offset(w, h * k / 8f))
            }
            val p = processed ?: return@Canvas
            val s = settings ?: return@Canvas
            val a = p.traces[1] ?: return@Canvas
            val b = p.traces[2] ?: return@Canvas
            val n = minOf(a.count, b.count)
            if (n < 2) return@Canvas
            val xa = a.samples()
            val yb = b.samples()
            val c1 = s.channel(1)
            val c2 = s.channel(2)
            fun x(v: Float) = (w / 2 + (v + c1.offset) / c1.scale * (w / 8)).toFloat()
            fun y(v: Float) = (h / 2 - (v + c2.offset) / c2.scale * (h / 8)).toFloat()
            // Thin the points to about 4000 so dense records stay smooth.
            val step = maxOf(1, n / 4000)
            val path = Path()
            path.moveTo(x(xa[0]), y(yb[0]))
            var i = step
            while (i < n) {
                path.lineTo(x(xa[i]), y(yb[i]))
                i += step
            }
            drawPath(path, Palette.ok.copy(alpha = 0.85f), style = Stroke(width = 1.5.dp.toPx()))
        }
        val phase = processed?.delay?.second
        Text(
            "XY  X=CH1 ${settings?.let { Units.format(it.channel(1).scale, "V") } ?: ""}/div  Y=CH2 ${settings?.let { Units.format(it.channel(2).scale, "V") } ?: ""}/div" +
                (phase?.let { "  Δφ ${"%.1f".format(it)}°" } ?: ""),
            color = Palette.textDim,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
        )
    }
}
