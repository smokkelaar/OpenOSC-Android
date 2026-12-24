package org.openosc.android.ui

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import org.openosc.core.analysis.Waterfall
import org.openosc.core.scope.Units
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow

/** A colour ramp from the noise floor to the peak: black, blue, cyan, yellow, white. */
private val RAMP: IntArray by lazy {
    val stops = listOf(
        0.0 to intArrayOf(0, 0, 0),
        0.25 to intArrayOf(10, 30, 140),
        0.5 to intArrayOf(0, 170, 210),
        0.75 to intArrayOf(250, 210, 40),
        1.0 to intArrayOf(255, 255, 255),
    )
    IntArray(256) { i ->
        val x = i / 255.0
        val k = stops.indexOfLast { it.first <= x }.coerceAtMost(stops.size - 2)
        val (x0, c0) = stops[k]
        val (x1, c1) = stops[k + 1]
        val f = ((x - x0) / (x1 - x0)).coerceIn(0.0, 1.0)
        val r = (c0[0] + (c1[0] - c0[0]) * f).toInt()
        val g = (c0[1] + (c1[1] - c0[1]) * f).toInt()
        val b = (c0[2] + (c1[2] - c0[2]) * f).toInt()
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/**
 * The spectrum over time, newest row at the top: colour is the level from [rangeDb] below the
 * peak up to the peak. [version] tells Compose when the rows changed.
 */
@Composable
fun WaterfallView(waterfall: Waterfall, version: Long, rangeDb: Float = 80f, modifier: Modifier = Modifier) {
    val density = LocalDensity.current.density
    val plotText = LocalScreen.current.plotText
    val text = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE } }
    val grid = remember { Paint().apply { style = Paint.Style.STROKE } }
    val bmpPaint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val image = remember(version) {
        val rows = waterfall.size
        if (rows == 0) {
            null
        } else {
            val cols = waterfall.columns
            val top = ceil(waterfall.peakDb() / 10f) * 10f
            val px = IntArray(cols * rows)
            for (r in 0 until rows) {
                val row = waterfall.row(r)
                for (c in 0 until cols) {
                    val x = ((row[c] - (top - rangeDb)) / rangeDb).coerceIn(0f, 1f)
                    px[r * cols + c] = RAMP[(x * 255).toInt()]
                }
            }
            Triple(Bitmap.createBitmap(px, cols, rows, Bitmap.Config.ARGB_8888), top, rows)
        }
    }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawIntoCanvas { c ->
            val nc = c.nativeCanvas
            text.textSize = 10.5f * density * plotText
            grid.color = Palette.grid.toArgb()
            nc.drawRect(0f, 0f, w, h, grid)
            if (image == null) {
                text.color = Palette.textDim.toArgb()
                val msg = "Waterfall: waiting for spectra"
                nc.drawText(msg, w / 2 - text.measureText(msg) / 2, h / 2, text)
                return@drawIntoCanvas
            }
            val (bmp, top, rows) = image
            // One row per frame from the top; rows fill the height once there are enough.
            val rowH = h / waterfall.maxRows
            nc.drawBitmap(bmp, Rect(0, 0, bmp.width, rows), RectF(0f, 0f, w, rowH * rows), bmpPaint)
            // Frequency marks, as on the spectrum.
            text.color = Palette.text.toArgb()
            if (waterfall.logAxis) {
                var d = 10.0.pow(ceil(log10(waterfall.fMin)))
                while (d < waterfall.fMax) {
                    val x = (log10(d / waterfall.fMin) / log10(waterfall.fMax / waterfall.fMin) * w).toFloat()
                    nc.drawLine(x, h - 6 * density, x, h, grid)
                    val label = Units.format(d, "Hz", 2)
                    // The last decade can lie against the right edge.
                    nc.drawText(label, minOf(x + 2 * density, w - text.measureText(label) - 2 * density), h - 4 * density, text)
                    d *= 10
                }
            } else {
                for (i in 1..4) {
                    val f = waterfall.fMax * i / 5
                    val x = w * i / 5
                    nc.drawLine(x, h - 6 * density, x, h, grid)
                    nc.drawText(Units.format(f, "Hz", 3), x + 2 * density, h - 4 * density, text)
                }
            }
            val legend = "${top.toInt()} dBV … ${(top - rangeDb).toInt()} dBV  ·  newest at the top"
            text.color = Palette.textDim.toArgb()
            nc.drawText(legend, w - text.measureText(legend) - 4 * density, 12 * density, text)
        }
    }
}
