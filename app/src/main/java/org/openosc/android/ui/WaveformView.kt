package org.openosc.android.ui

import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import org.openosc.android.CursorMode
import org.openosc.android.quantity
import org.openosc.android.ReferenceTrace
import org.openosc.android.ViewOptions
import org.openosc.core.analysis.DisplayTrace
import org.openosc.core.analysis.MATH_CHANNEL
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.dsp.Analysis
import org.openosc.core.dsp.DecodedKind
import org.openosc.core.model.ScopeSettings
import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** What a touch on the plot asks for; the screen turns it into instrument or view changes. */
sealed class PlotGesture {
    /** Horizontal drag, as a fraction of the plot width (positive = content moves right). */
    data class Pan(val dxFrac: Float) : PlotGesture()

    /** Pinch; factor > 1 zooms in, around [centerFrac] of the width. */
    data class Zoom(val factor: Float, val centerFrac: Float) : PlotGesture()

    /** Vertical drag at the left edge: offset of the selected channel, in divisions (up = positive). */
    data class Offset(val dyDiv: Float) : PlotGesture()

    /** Vertical drag at the right edge: trigger level, in divisions. */
    data class Level(val dyDiv: Float) : PlotGesture()

    /** A cursor moved: 0/1 time cursors (x fraction), 2/3 voltage cursors (y fraction). */
    data class Cursor(val which: Int, val frac: Float) : PlotGesture()

    /** Shift and the mouse wheel: V/div of the selected channel, one step up (+1) or down (-1). */
    data class Scale(val dir: Int) : PlotGesture()

    data object DoubleTap : PlotGesture()

    data object End : PlotGesture()
}

/** Shared vertical mapping: volts to screen divisions for a channel. */
class VerticalMap(private val settings: ScopeSettings?, private val view: ViewOptions, private val mathAutoScale: Double) {
    fun scale(ch: Int): Double = when (ch) {
        MATH_CHANNEL -> if (view.mathScale > 0) view.mathScale else mathAutoScale
        else -> settings?.channel(ch)?.scale ?: 1.0
    }

    fun offset(ch: Int): Double = when (ch) {
        MATH_CHANNEL -> view.mathOffset
        else -> settings?.channel(ch)?.offset ?: 0.0
    }

    /** Divisions above the center line. */
    fun div(ch: Int, v: Double): Double = (v + offset(ch)) / scale(ch)

    fun volts(ch: Int, div: Double): Double = div * scale(ch) - offset(ch)
}

private class Persistence {
    val frames = ArrayDeque<Map<Int, FloatArray>>()
    var lastSource: Any? = null
}

private class Buffers {
    var seg = FloatArray(16384)

    fun ensure(n: Int) {
        if (seg.size < n) seg = FloatArray(max(n, seg.size * 2))
    }
}

/** One notch of the wheel: just past what a running scope needs for one step of the time base. */
private const val WHEEL_ZOOM = 1.4f

@Composable
fun WaveformView(
    processed: ProcessedFrame?,
    settings: ScopeSettings?,
    window: Pair<Double, Double>,
    view: ViewOptions,
    reference: List<ReferenceTrace>,
    mathAutoScale: Double,
    triggerState: String?,
    onGesture: (PlotGesture) -> Unit,
    modifier: Modifier = Modifier,
    /** Search matches (start time, width), marked along the top of the plot. */
    marks: List<Pair<Double, Double?>> = emptyList(),
    /** The selected match, drawn brighter. */
    markSelected: Int = -1,
) {
    val density = LocalDensity.current.density
    val plotText = LocalScreen.current.plotText
    val persistence = remember { Persistence() }
    val buffers = remember { Buffers() }
    val tracePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    }
    val gridPaint = remember { Paint().apply { style = Paint.Style.STROKE } }
    val textPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE } }
    val fillPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }

    // The gesture loops outlive many frames: they must see the latest state, not the first one.
    val onGestureNow by rememberUpdatedState(onGesture)
    val viewNow by rememberUpdatedState(view)
    val gestureModifier = Modifier
        .pointerInput(view.cursors) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                val divPx = h / 8f
                val slop = 28f * density
                // Which handle did the finger land on?
                var cursor = -1
                if (view.cursors == CursorMode.TIME || view.cursors == CursorMode.BOTH) {
                    if (abs(down.position.x - viewNow.cursorT1 * w) < slop) cursor = 0
                    else if (abs(down.position.x - viewNow.cursorT2 * w) < slop) cursor = 1
                }
                if (cursor < 0 && (view.cursors == CursorMode.VOLTAGE || view.cursors == CursorMode.BOTH)) {
                    if (abs(down.position.y - viewNow.cursorV1 * h) < slop) cursor = 2
                    else if (abs(down.position.y - viewNow.cursorV2 * h) < slop) cursor = 3
                }
                val region = when {
                    cursor >= 0 -> 0
                    down.position.x > w * 0.88f -> 2 // trigger level
                    down.position.x < w * 0.12f -> 1 // channel offset
                    else -> 3
                }
                var moved = false
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.none { it.pressed }) break
                    val pan = event.calculatePan()
                    val zoom = event.calculateZoom()
                    val multi = event.changes.count { it.pressed } > 1
                    if (pan != Offset.Zero || zoom != 1f) moved = true
                    when {
                        region == 0 -> {
                            val p = event.changes.first().position
                            if (cursor < 2) onGestureNow(PlotGesture.Cursor(cursor, (p.x / w).coerceIn(0f, 1f)))
                            else onGestureNow(PlotGesture.Cursor(cursor, (p.y / h).coerceIn(0f, 1f)))
                        }
                        multi -> {
                            if (zoom != 1f) {
                                val c = event.calculateCentroid()
                                onGestureNow(PlotGesture.Zoom(zoom, (c.x / w).coerceIn(0f, 1f)))
                            }
                            if (pan.x != 0f) onGestureNow(PlotGesture.Pan(pan.x / w))
                        }
                        region == 1 -> if (pan.y != 0f) onGestureNow(PlotGesture.Offset(-pan.y / divPx))
                        region == 2 -> if (pan.y != 0f) onGestureNow(PlotGesture.Level(-pan.y / divPx))
                        else -> if (pan.x != 0f) onGestureNow(PlotGesture.Pan(pan.x / w))
                    }
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
                if (moved) onGestureNow(PlotGesture.End)
            }
        }
        .pointerInput(Unit) {
            // Mouse wheel on a tablet or a Chromebook: the time base (or the zoom) under the pointer.
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type != PointerEventType.Scroll) continue
                    val change = event.changes.first()
                    val dy = change.scrollDelta.y.takeIf { it != 0f } ?: change.scrollDelta.x
                    if (dy == 0f) continue
                    if (event.keyboardModifiers.isShiftPressed) {
                        onGestureNow(PlotGesture.Scale(if (dy > 0) 1 else -1))
                    } else {
                        onGestureNow(PlotGesture.Zoom(if (dy < 0) WHEEL_ZOOM else 1 / WHEEL_ZOOM, (change.position.x / size.width).coerceIn(0f, 1f)))
                        onGestureNow(PlotGesture.End)
                    }
                    change.consume()
                }
            }
        }
        .pointerInput(Unit) {
            detectTapGestures(onDoubleTap = { onGestureNow(PlotGesture.DoubleTap) })
        }

    Canvas(modifier = modifier.then(gestureModifier)) {
        val w = size.width
        val h = size.height
        val (tL, tR) = window
        val span = (tR - tL).takeIf { it > 0 } ?: 1e-3
        val map = VerticalMap(settings, view, mathAutoScale)
        fun xOf(t: Double): Float = ((t - tL) / span * w).toFloat()
        fun yOf(ch: Int, v: Double): Float = (h / 2f - map.div(ch, v) * h / 8f).toFloat()

        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            // ---------------- grid
            gridPaint.strokeWidth = 1f
            gridPaint.color = Palette.grid.toArgb()
            gridPaint.pathEffect = DashPathEffect(floatArrayOf(2f * density, 4f * density), 0f)
            for (i in 1 until 10) {
                val x = w * i / 10f
                if (i != 5) nc.drawLine(x, 0f, x, h, gridPaint)
            }
            for (j in 1 until 8) {
                val y = h * j / 8f
                if (j != 4) nc.drawLine(0f, y, w, y, gridPaint)
            }
            gridPaint.pathEffect = null
            gridPaint.color = Palette.gridStrong.toArgb()
            nc.drawLine(w / 2f, 0f, w / 2f, h, gridPaint)
            nc.drawLine(0f, h / 2f, w, h / 2f, gridPaint)
            // Minor ticks on the center lines.
            for (i in 0..50) {
                val x = w * i / 50f
                nc.drawLine(x, h / 2f - 3 * density, x, h / 2f + 3 * density, gridPaint)
            }
            for (j in 0..40) {
                val y = h * j / 40f
                nc.drawLine(w / 2f - 3 * density, y, w / 2f + 3 * density, y, gridPaint)
            }
            nc.drawRect(0f, 0f, w, h, gridPaint)

            // ---------------- reference traces
            if (view.reference) {
                tracePaint.strokeWidth = 1.5f * density
                for (r in reference) {
                    tracePaint.color = Palette.ref.copy(alpha = 0.7f).toArgb()
                    val n = polyline(buffers, r.v, null, r.t0, r.dt, tL, tR, w, ::xOf) { yOf(r.channel, it.toDouble()) }
                    if (n > 0) nc.drawLines(buffers.seg, 0, n, tracePaint)
                }
            }

            // ---------------- live traces (and their afterglow)
            val traces = processed?.traces.orEmpty()
            val current = HashMap<Int, FloatArray>()
            val order = listOf(MATH_CHANNEL, 2, 1).filter { traces.containsKey(it) }
            if (view.persistence > 0) {
                val n = persistence.frames.size
                persistence.frames.forEachIndexed { idx, f ->
                    val alpha = 0.08f + 0.35f * (idx + 1) / (n + 1)
                    tracePaint.strokeWidth = 1.5f * density
                    for ((ch, seg) in f) {
                        tracePaint.color = Palette.channel(ch).copy(alpha = alpha).toArgb()
                        nc.drawLines(seg, 0, seg.size, tracePaint)
                    }
                }
            }
            for (ch in order) {
                val t = traces[ch] ?: continue
                val n = drawTrace(buffers, t, tL, tR, w, view.sinc, ::xOf) { yOf(ch, it.toDouble()) }
                if (n <= 0) continue
                tracePaint.strokeWidth = (if (ch == MATH_CHANNEL) 1.6f else 2f) * density
                tracePaint.color = Palette.channel(ch).toArgb()
                nc.drawLines(buffers.seg, 0, n, tracePaint)
                if (view.persistence > 0) current[ch] = buffers.seg.copyOf(n)
            }
            if (view.persistence > 0 && processed != null && processed !== persistence.lastSource) {
                persistence.lastSource = processed
                persistence.frames.addLast(current)
                while (persistence.frames.size > view.persistence) persistence.frames.removeFirst()
            } else if (view.persistence == 0 && persistence.frames.isNotEmpty()) {
                persistence.frames.clear()
            }

            // ---------------- markers: channel zero levels, trigger point and level
            textPaint.textSize = 11f * density * plotText
            settings?.let { s ->
                for (ch in 1..2) {
                    if (!s.channel(ch).enabled) continue
                    val y = keepInside(yOf(ch, 0.0), 8 * density, h)
                    fillPaint.color = Palette.channel(ch).toArgb()
                    val path = android.graphics.Path().apply {
                        moveTo(0f, y - 7 * density)
                        lineTo(12 * density, y - 7 * density)
                        lineTo(18 * density, y)
                        lineTo(12 * density, y + 7 * density)
                        lineTo(0f, y + 7 * density)
                        close()
                    }
                    nc.drawPath(path, fillPaint)
                    textPaint.color = Palette.background.toArgb()
                    nc.drawText("$ch", 3 * density, y + 4 * density, textPaint)
                }
                // Search matches: a bar along the top over each match's width (at least a tick).
                if (marks.isNotEmpty()) {
                    for ((i, m) in marks.withIndex()) {
                        val x0 = xOf(m.first)
                        val x1 = maxOf(xOf(m.first + (m.second ?: 0.0)), x0 + 2 * density)
                        if (x1 < 0f || x0 > w) continue
                        fillPaint.color = (if (i == markSelected) Palette.accent else Palette.warn).toArgb()
                        nc.drawRect(x0, 0f, x1, (if (i == markSelected) 6f else 4f) * density, fillPaint)
                    }
                }
                val tx = xOf(0.0)
                if (tx in 0f..w) {
                    fillPaint.color = Palette.trigger.toArgb()
                    val p = android.graphics.Path().apply {
                        moveTo(tx - 7 * density, 0f)
                        lineTo(tx + 7 * density, 0f)
                        lineTo(tx, 10 * density)
                        close()
                    }
                    nc.drawPath(p, fillPaint)
                }
                s.triggerLevel?.let { lv ->
                    val y = keepInside(yOf(s.triggerSource, lv), 6 * density, h)
                    fillPaint.color = Palette.channel(s.triggerSource).toArgb()
                    val p = android.graphics.Path().apply {
                        moveTo(w, y - 7 * density)
                        lineTo(w - 12 * density, y)
                        lineTo(w, y + 7 * density)
                        close()
                    }
                    nc.drawPath(p, fillPaint)
                    gridPaint.color = Palette.channel(s.triggerSource).copy(alpha = 0.35f).toArgb()
                    gridPaint.pathEffect = DashPathEffect(floatArrayOf(6f * density, 6f * density), 0f)
                    nc.drawLine(0f, y, w - 12 * density, y, gridPaint)
                    gridPaint.pathEffect = null
                }
            }

            // ---------------- decoded protocol lane
            val decoded = processed?.decoded.orEmpty()
            if (decoded.isNotEmpty()) {
                val laneH = 18f * density * plotText
                val top = h - laneH - 2 * density
                textPaint.textSize = 11f * density * plotText
                // Bus frames (CAN, LIN) read as hex; serial text as characters.
                val hexBytes = decoded.any { it.kind == DecodedKind.ID }
                for (d in decoded) {
                    val x0 = xOf(d.tStart)
                    val x1 = xOf(d.tEnd)
                    if (x1 < 0 || x0 > w) continue
                    val bad = d.parityError || d.framingError || d.nack || d.kind == DecodedKind.ERROR
                    val color = when {
                        bad -> Palette.bad
                        d.kind == DecodedKind.ADDRESS || d.kind == DecodedKind.ID -> Palette.warn
                        d.kind == DecodedKind.START || d.kind == DecodedKind.STOP || d.kind == DecodedKind.RESTART ||
                            d.kind == DecodedKind.SYNC || d.kind == DecodedKind.ACK || d.kind == DecodedKind.CHECKSUM -> Palette.ok
                        d.kind == DecodedKind.LENGTH -> Palette.textDim
                        else -> Palette.accent
                    }
                    fillPaint.color = color.copy(alpha = 0.28f).toArgb()
                    val l = max(0f, x0)
                    val r = min(w, max(x1, x0 + 3 * density))
                    nc.drawRoundRect(l, top, r, top + laneH, 4 * density, 4 * density, fillPaint)
                    // A narrow box (a CAN length field) gets the short form, such as "5" for "DLC 5".
                    var label = d.label(hex = hexBytes)
                    var tw = textPaint.measureText(label)
                    if (r - l <= tw + 4 * density && (d.kind == DecodedKind.LENGTH || d.kind == DecodedKind.CHECKSUM) && label.contains(' ')) {
                        label = label.substringAfterLast(' ')
                        tw = textPaint.measureText(label)
                    }
                    // Words that do not fit keep what tells most: the number at the end, else the start.
                    if (r - l <= tw + 4 * density && d.kind == DecodedKind.TEXT) {
                        val end = label.substringAfterLast(' ')
                        label = if (end.any { it.isDigit() }) end else label.take(textPaint.breakText(label, true, r - l - 5 * density, null))
                        tw = textPaint.measureText(label)
                    }
                    if (label.isNotEmpty() && r - l > tw + 4 * density) {
                        textPaint.color = color.toArgb()
                        nc.drawText(label, (l + r) / 2 - tw / 2, top + laneH - 5 * density, textPaint)
                    }
                }
            }

            // ---------------- cursors
            if (view.cursors != CursorMode.OFF) {
                gridPaint.color = Palette.cursor.toArgb()
                gridPaint.strokeWidth = 1.2f * density
                gridPaint.pathEffect = DashPathEffect(floatArrayOf(8f * density, 4f * density), 0f)
                val lines = ArrayList<String>()
                if (view.cursors == CursorMode.TIME || view.cursors == CursorMode.BOTH) {
                    val x1 = view.cursorT1 * w
                    val x2 = view.cursorT2 * w
                    nc.drawLine(x1, 0f, x1, h, gridPaint)
                    nc.drawLine(x2, 0f, x2, h, gridPaint)
                    val t1 = tL + view.cursorT1 * span
                    val t2 = tL + view.cursorT2 * span
                    val dt = t2 - t1
                    lines += "t1 ${Units.format(t1, "s")}  t2 ${Units.format(t2, "s")}"
                    lines += "Δt ${Units.format(dt, "s")}  1/Δt ${Units.format(if (dt != 0.0) 1 / abs(dt) else null, "Hz")}"
                    // Values of each trace at the two time cursors.
                    for ((ch, t) in traces) {
                        val a = valueAt(t, t1)
                        val b = valueAt(t, t2)
                        if (a != null || b != null) lines += "${chName(ch)} ${view.quantity(ch, a)} → ${view.quantity(ch, b)}" + if (a != null && b != null) "  Δ ${view.quantity(ch, b - a)}" else ""
                        fillPaint.color = Palette.channel(ch).toArgb()
                        for ((v, x) in listOf(a to x1, b to x2)) if (v != null) nc.drawCircle(x, yOf(ch, v).coerceIn(0f, h), 4 * density, fillPaint)
                    }
                }
                if (view.cursors == CursorMode.VOLTAGE || view.cursors == CursorMode.BOTH) {
                    val y1 = view.cursorV1 * h
                    val y2 = view.cursorV2 * h
                    nc.drawLine(0f, y1, w, y1, gridPaint)
                    nc.drawLine(0f, y2, w, y2, gridPaint)
                    val ch = view.cursorChannel
                    val v1 = map.volts(ch, (h / 2 - y1) / (h / 8.0))
                    val v2 = map.volts(ch, (h / 2 - y2) / (h / 8.0))
                    lines += "${chName(ch)} V1 ${view.quantity(ch, v1)}  V2 ${view.quantity(ch, v2)}  ΔV ${view.quantity(ch, v1 - v2)}"
                }
                gridPaint.pathEffect = null
                gridPaint.strokeWidth = 1f
                textPaint.textSize = 11.5f * density * plotText
                val lh = 14f * density * plotText
                val boxW = lines.maxOfOrNull { textPaint.measureText(it) }?.plus(12 * density) ?: 0f
                fillPaint.color = Palette.background.copy(alpha = 0.78f).toArgb()
                nc.drawRoundRect(24 * density, 6 * density, 24 * density + boxW, 10 * density + lh * lines.size, 6 * density, 6 * density, fillPaint)
                textPaint.color = Palette.cursor.toArgb()
                lines.forEachIndexed { i, s -> nc.drawText(s, 30 * density, 6 * density + lh * (i + 1), textPaint) }
            }

            if (processed == null) {
                textPaint.textSize = 14f * density * plotText
                textPaint.color = Palette.textDim.toArgb()
                val msg = if (triggerState == "WAIT") "Waiting for trigger…" else "Waiting for data…"
                nc.drawText(msg, w / 2 - textPaint.measureText(msg) / 2, h / 2 - 12 * density, textPaint)
            }
        }
    }
}

fun chName(ch: Int) = if (ch == MATH_CHANNEL) "M" else "CH$ch"

/** Linear value of a trace at time t, or null outside it. */
fun valueAt(t: DisplayTrace, time: Double): Double? {
    val u = (time - t.t0) / t.dt
    if (u < 0 || u > t.count - 1) return null
    val v = t.samples()
    val i = floor(u).toInt().coerceIn(0, t.count - 1)
    val j = min(i + 1, t.count - 1)
    val f = u - i
    return v[i] + (v[j] - v[i]) * f
}

/**
 * Fills [b] with line segments for a trace and returns the number of floats used. Dense data
 * is drawn as a min/max column per pixel; sparse raw data optionally as the sin(x)/x curve.
 */
private inline fun drawTrace(
    b: Buffers,
    t: DisplayTrace,
    tL: Double,
    tR: Double,
    w: Float,
    sinc: Boolean,
    xOf: (Double) -> Float,
    yOf: (Float) -> Float,
): Int {
    val span = tR - tL
    if (t.count < 2 || span <= 0) return 0
    val samplesPerPx = span / w / t.dt
    if (samplesPerPx > 1.5) return envelope(b, t.min, t.max, t.t0, t.dt, tL, tR, w, yOf)
    if (sinc && t.max == null && samplesPerPx < 0.25) {
        val a = max(tL, t.t0)
        val e = min(tR, t.tEnd)
        val pts = ((e - a) / span * w / 2).toInt().coerceIn(2, 4096)
        if (e > a) {
            val out = Analysis.resample(t.min, t.t0, t.dt, a, (e - a) / (pts - 1), pts, sinc = true)
            if (out != null) return polyline(b, out, null, a, (e - a) / (pts - 1), tL, tR, w, xOf, yOf)
        }
    }
    return polyline(b, t.min, t.max, t.t0, t.dt, tL, tR, w, xOf, yOf)
}

private inline fun polyline(
    b: Buffers,
    lo: FloatArray,
    hi: FloatArray?,
    t0: Double,
    dt: Double,
    tL: Double,
    tR: Double,
    w: Float,
    xOf: (Double) -> Float,
    yOf: (Float) -> Float,
): Int {
    val n = lo.size
    if (n < 2) return 0
    val i0 = max(0, floor((tL - t0) / dt).toInt() - 1)
    val i1 = min(n - 1, ceil((tR - t0) / dt).toInt() + 1)
    if (i1 <= i0) return 0
    val segs = (i1 - i0) * (if (hi != null) 3 else 1) + 2
    b.ensure(segs * 4)
    val s = b.seg
    var k = 0
    var px = xOf(t0 + i0 * dt)
    var py = yOf(lo[i0])
    var pyh = if (hi != null) yOf(hi[i0]) else 0f
    for (i in i0 + 1..i1) {
        val x = xOf(t0 + i * dt)
        val y = yOf(lo[i])
        s[k++] = px; s[k++] = py; s[k++] = x; s[k++] = y
        if (hi != null) {
            val yh = yOf(hi[i])
            s[k++] = px; s[k++] = pyh; s[k++] = x; s[k++] = yh
            s[k++] = x; s[k++] = y; s[k++] = x; s[k++] = yh
            pyh = yh
        }
        px = x
        py = y
    }
    @Suppress("UNUSED_VARIABLE") val unused = w
    return k
}

private inline fun envelope(
    b: Buffers,
    lo: FloatArray,
    hi: FloatArray?,
    t0: Double,
    dt: Double,
    tL: Double,
    tR: Double,
    w: Float,
    yOf: (Float) -> Float,
): Int {
    val cols = w.toInt().coerceAtLeast(1)
    b.ensure(cols * 4 + 8)
    val s = b.seg
    val n = lo.size
    val colT = (tR - tL) / cols
    var k = 0
    var prevLast = Float.NaN
    for (c in 0 until cols) {
        val ta = tL + c * colT
        val tb = ta + colT
        var ia = ceil((ta - t0) / dt).toInt()
        var ib = floor((tb - t0) / dt).toInt()
        if (ib < 0 || ia > n - 1) {
            prevLast = Float.NaN
            continue
        }
        ia = ia.coerceIn(0, n - 1)
        ib = ib.coerceIn(0, n - 1)
        if (ib < ia) ib = ia
        var mn = Float.MAX_VALUE
        var mx = -Float.MAX_VALUE
        for (i in ia..ib) {
            val a = lo[i]
            val z = hi?.get(i) ?: a
            if (a < mn) mn = a
            if (z > mx) mx = z
        }
        if (!prevLast.isNaN()) {
            if (prevLast < mn) mn = prevLast
            if (prevLast > mx) mx = prevLast
        }
        prevLast = hi?.get(ib) ?: lo[ib]
        val x = c + 0.5f
        var y1 = yOf(mx)
        val y2 = yOf(mn)
        if (abs(y2 - y1) < 1f) y1 = y2 - 1f
        s[k++] = x; s[k++] = y1; s[k++] = x; s[k++] = y2
    }
    return k
}

/** [y] at least [margin] away from both edges of a plot of height [h]; the middle when the plot is too low for that. */
internal fun keepInside(y: Float, margin: Float, h: Float): Float = if (h < 2 * margin) h / 2 else y.coerceIn(margin, h - margin)
