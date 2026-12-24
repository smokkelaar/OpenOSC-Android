package org.openosc.android.ui

import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import org.openosc.core.analysis.HarmonicReport
import org.openosc.core.dsp.Spectrum
import org.openosc.core.scope.Units
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Spectrum in dBV over a log (or linear) frequency axis, with peak and harmonic markers. */
@Composable
fun SpectrumView(
    spectrum: Spectrum?,
    harmonics: HarmonicReport?,
    channel: Int,
    logAxis: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current.density
    val plotText = LocalScreen.current.plotText
    val line = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE } }
    val grid = remember { Paint().apply { style = Paint.Style.STROKE } }
    val text = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE } }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawIntoCanvas { c ->
            val nc = c.nativeCanvas
            text.textSize = 10.5f * density * plotText
            grid.color = Palette.grid.toArgb()
            grid.strokeWidth = 1f
            nc.drawRect(0f, 0f, w, h, grid)
            if (spectrum == null || spectrum.bins < 4) {
                text.color = Palette.textDim.toArgb()
                val msg = "Spectrum: waiting for data"
                nc.drawText(msg, w / 2 - text.measureText(msg) / 2, h / 2, text)
                return@drawIntoCanvas
            }
            val nyq = spectrum.binHz * (spectrum.bins - 1)
            val fMin = if (logAxis) max(spectrum.binHz, nyq / 1e5) else 0.0
            val top = (ceil(spectrum.peakDbv / 10.0) * 10.0 + 10.0).coerceAtLeast(-40.0)
            val bottom = top - 110.0
            fun xOf(f: Double): Float = if (logAxis) {
                ((log10(max(f, fMin)) - log10(fMin)) / (log10(nyq) - log10(fMin)) * w).toFloat()
            } else {
                (f / nyq * w).toFloat()
            }
            fun yOf(db: Double): Float = ((top - db) / (top - bottom) * h).toFloat()
            // dB grid every 20 dB
            grid.pathEffect = DashPathEffect(floatArrayOf(2f * density, 4f * density), 0f)
            var db = floor(top / 20) * 20
            text.color = Palette.textDim.toArgb()
            while (db > bottom) {
                val y = yOf(db)
                nc.drawLine(0f, y, w, y, grid)
                nc.drawText("${db.toInt()} dBV", 4 * density, y - 2 * density, text)
                db -= 20
            }
            // decades
            if (logAxis) {
                var d = 10.0.pow(ceil(log10(fMin)))
                while (d < nyq) {
                    val x = xOf(d)
                    nc.drawLine(x, 0f, x, h, grid)
                    val label = Units.format(d, "Hz", 2)
                    // The last decade can lie against the right edge.
                    nc.drawText(label, minOf(x + 2 * density, w - text.measureText(label) - 2 * density), h - 4 * density, text)
                    d *= 10
                }
            } else {
                for (i in 1..4) {
                    val f = nyq * i / 5
                    val x = xOf(f)
                    nc.drawLine(x, 0f, x, h, grid)
                    nc.drawText(Units.format(f, "Hz", 3), x + 2 * density, h - 4 * density, text)
                }
            }
            grid.pathEffect = null
            // max hold first, dimmer, under the live (or averaged) trace
            spectrum.hold?.let { hold ->
                drawColumns(nc, hold, spectrum, w, h, logAxis, fMin, nyq, ::yOf, line, Palette.textDim.toArgb(), 1.2f * density)
            }
            // trace: max per pixel column
            val cols = w.toInt().coerceAtLeast(1)
            val pts = FloatArray(cols * 4)
            var k = 0
            var px = -1f
            var py = 0f
            var bin = 1
            for (col in 0 until cols) {
                val fEnd = if (logAxis) 10.0.pow(log10(fMin) + (col + 1).toDouble() / cols * (log10(nyq) - log10(fMin))) else nyq * (col + 1) / cols
                val endBin = min(spectrum.bins - 1, (fEnd / spectrum.binHz).toInt())
                if (endBin < bin) continue
                var m = -400.0
                for (b in bin..endBin) m = max(m, spectrum.dbv[b].toDouble())
                bin = endBin + 1
                val x = col + 0.5f
                val y = yOf(m).coerceIn(0f, h)
                if (px >= 0 && k + 4 <= pts.size) {
                    pts[k++] = px; pts[k++] = py; pts[k++] = x; pts[k++] = y
                }
                px = x
                py = y
            }
            line.color = Palette.channel(channel).toArgb()
            line.strokeWidth = 1.6f * density
            nc.drawLines(pts, 0, k, line)
            // peak + harmonics
            val peakX = xOf(spectrum.peakHz)
            text.color = Palette.trigger.toArgb()
            line.color = Palette.trigger.toArgb()
            line.strokeWidth = 1f
            nc.drawLine(peakX, yOf(spectrum.peakDbv), peakX, yOf(spectrum.peakDbv) - 14 * density, line)
            val label = "Peak ${Units.format(spectrum.peakHz, "Hz", 4)}  ${"%.1f".format(spectrum.peakDbv)} dBV"
            nc.drawText(label, min(w - text.measureText(label) - 4 * density, max(4 * density, peakX + 4 * density)), 14 * density, text)
            if (harmonics != null) {
                text.color = Palette.textDim.toArgb()
                harmonics.harmonicsDbc.forEachIndexed { i, dbc ->
                    if (dbc == null) return@forEachIndexed
                    val f = harmonics.fundamentalHz * (i + 2)
                    val x = xOf(f)
                    if (x in 0f..w) nc.drawText("${i + 2}", x - 3 * density, yOf(harmonics.fundamentalDbv + dbc) - 4 * density, text)
                }
                val thd = "THD %.2f%%  SINAD %.1f dB".format(harmonics.thdPercent, harmonics.sinadDb)
                text.color = Palette.text.toArgb()
                nc.drawText(thd, w - text.measureText(thd) - 4 * density, 28 * density, text)
            }
        }
    }
}

/** One spectrum array as the max per pixel column, for the max-hold trace. */
private fun drawColumns(
    nc: android.graphics.Canvas,
    dbv: FloatArray,
    spectrum: Spectrum,
    w: Float,
    h: Float,
    logAxis: Boolean,
    fMin: Double,
    nyq: Double,
    yOf: (Double) -> Float,
    line: Paint,
    color: Int,
    width: Float,
) {
    val cols = w.toInt().coerceAtLeast(1)
    val pts = FloatArray(cols * 4)
    var k = 0
    var px = -1f
    var py = 0f
    var bin = 1
    for (col in 0 until cols) {
        val fEnd = if (logAxis) 10.0.pow(log10(fMin) + (col + 1).toDouble() / cols * (log10(nyq) - log10(fMin))) else nyq * (col + 1) / cols
        val endBin = min(spectrum.bins - 1, (fEnd / spectrum.binHz).toInt())
        if (endBin < bin) continue
        var m = -400.0
        for (b in bin..endBin) m = max(m, dbv[b].toDouble())
        bin = endBin + 1
        val x = col + 0.5f
        val y = yOf(m).coerceIn(0f, h)
        if (px >= 0 && k + 4 <= pts.size) {
            pts[k++] = px; pts[k++] = py; pts[k++] = x; pts[k++] = y
        }
        px = x
        py = y
    }
    line.color = color
    line.strokeWidth = width
    nc.drawLines(pts, 0, k, line)
}
