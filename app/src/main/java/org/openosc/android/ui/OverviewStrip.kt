package org.openosc.android.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import org.openosc.core.model.Frame
import kotlin.math.max
import kotlin.math.min

/**
 * The whole record as a min/max strip with a box around the part on screen. Tapping or dragging
 * asks to center the view there (time in seconds, trigger-relative).
 */
@Composable
fun OverviewStrip(
    overview: Frame?,
    window: Pair<Double, Double>,
    onSeek: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current.density
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val traces = overview?.traces.orEmpty()
    val t0 = traces.minOfOrNull { it.t0 } ?: 0.0
    val t1 = traces.maxOfOrNull { it.tEnd } ?: 0.0
    val span = t1 - t0
    val seek by rememberUpdatedState(onSeek)
    val seekModifier = Modifier
        .pointerInput(t0, span) {
            detectTapGestures { p -> if (span > 0) seek(t0 + p.x / size.width * span) }
        }
        .pointerInput(t0, span) {
            detectDragGestures { change, _ -> if (span > 0) seek(t0 + change.position.x / size.width * span) }
        }
    Canvas(modifier.then(seekModifier)) {
        val w = size.width
        val h = size.height
        drawIntoCanvas { c ->
            val nc = c.nativeCanvas
            paint.style = Paint.Style.FILL
            paint.color = Palette.surface.toArgb()
            nc.drawRect(0f, 0f, w, h, paint)
            if (span <= 0) return@drawIntoCanvas
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            for (t in traces) {
                var lo = Float.MAX_VALUE
                var hi = -Float.MAX_VALUE
                for (v in t.min) lo = min(lo, v)
                for (v in t.max ?: t.min) hi = max(hi, v)
                val range = (hi - lo).takeIf { it > 1e-9f } ?: 1f
                paint.color = Palette.channel(t.channel).copy(alpha = 0.8f).toArgb()
                val cols = w.toInt()
                for (col in 0 until cols) {
                    val ia = ((col.toDouble() / cols * span) / t.dt).toInt().coerceIn(0, t.count - 1)
                    val ib = (((col + 1).toDouble() / cols * span) / t.dt).toInt().coerceIn(ia, t.count - 1)
                    var a = Float.MAX_VALUE
                    var b = -Float.MAX_VALUE
                    for (i in ia..ib) {
                        a = min(a, t.min[i])
                        b = max(b, t.max?.get(i) ?: t.min[i])
                    }
                    val y1 = h - 2 - (b - lo) / range * (h - 4)
                    val y2 = h - 2 - (a - lo) / range * (h - 4)
                    nc.drawLine(col + 0.5f, y1, col + 0.5f, max(y2, y1 + 1), paint)
                }
            }
            val x0 = ((window.first - t0) / span * w).toFloat()
            val x1 = ((window.second - t0) / span * w).toFloat()
            paint.color = Palette.accent.copy(alpha = 0.18f).toArgb()
            paint.style = Paint.Style.FILL
            nc.drawRect(max(0f, x0), 0f, min(w, max(x1, x0 + 2 * density)), h, paint)
            paint.style = Paint.Style.STROKE
            paint.color = Palette.accent.toArgb()
            paint.strokeWidth = 1.5f * density
            nc.drawRect(max(0f, x0), 1f, min(w, max(x1, x0 + 2 * density)), h - 1, paint)
            // trigger point
            val tx = ((0.0 - t0) / span * w).toFloat()
            paint.color = Palette.trigger.toArgb()
            nc.drawLine(tx, 0f, tx, h, paint)
        }
    }
}
