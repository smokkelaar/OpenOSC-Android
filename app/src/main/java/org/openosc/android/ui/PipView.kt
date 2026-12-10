package org.openosc.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.dsp.Measurement
import org.openosc.core.scope.Units

/** What the floating (picture-in-picture) window shows: the meter reading or a small scope. */
@Composable
fun PipView(vm: AppViewModel) {
    val content by vm.pipContent.collectAsState()
    Box(Modifier.fillMaxSize().background(Palette.background)) {
        when (content) {
            AppViewModel.PipContent.METER -> PipMeter(vm)
            AppViewModel.PipContent.SCOPE -> PipScope(vm)
        }
    }
}

@Composable
private fun PipMeter(vm: AppViewModel) {
    DisposableEffect(Unit) {
        vm.meterNeeded(false)
        onDispose { }
    }
    val mv by vm.assistant.view.collectAsState()
    val tally by vm.assistant.tally.collectAsState()
    val opts by vm.assistant.options.collectAsState()
    val r = mv.reading
    val unit = r?.function?.unit ?: ""
    Column(Modifier.fillMaxSize().padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(r?.function?.label ?: "Meter", color = Palette.textDim, fontSize = 11.sp)
        Text(
            when {
                r == null -> "--"
                r.overload && !mv.hold -> "OL"
                else -> Units.format(mv.display, unit, 5)
            },
            color = if (mv.hold) Palette.warn else Palette.ok,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 30.sp,
        )
        if (opts.sort != null) {
            tally.last?.let { Text(it.label, color = if (it.name == "PASS") Palette.ok else Palette.bad, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
        } else {
            mv.stats?.let { s -> Text("${Units.format(s.min, unit, 4)} … ${Units.format(s.max, unit, 4)}", color = Palette.textDim, fontSize = 10.sp) }
        }
    }
}

@Composable
private fun PipScope(vm: AppViewModel) {
    val engine by vm.engine.collectAsState()
    val settingsFlow = engine?.settings
    val s = collectOrNull(settingsFlow)
    val p by vm.processed.collectAsState()
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            for (k in 1..9) drawLine(if (k == 5) Palette.gridStrong else Palette.grid, Offset(w * k / 10f, 0f), Offset(w * k / 10f, h))
            for (k in 1..7) drawLine(if (k == 4) Palette.gridStrong else Palette.grid, Offset(0f, h * k / 8f), Offset(w, h * k / 8f))
            val frame = p ?: return@Canvas
            val settings = s ?: return@Canvas
            for (ch in 1..2) {
                val t = frame.traces[ch] ?: continue
                val c = settings.channel(ch)
                if (!c.enabled || t.count < 2) continue
                val v = t.samples()
                val step = maxOf(1, v.size / (w.toInt().coerceAtLeast(1) * 2))
                val path = Path()
                var first = true
                var i = 0
                while (i < v.size) {
                    val x = i.toFloat() / (v.size - 1) * w
                    val y = (h / 2 - (v[i] + c.offset) / c.scale * (h / 8)).toFloat().coerceIn(0f, h)
                    if (first) path.moveTo(x, y) else path.lineTo(x, y)
                    first = false
                    i += step
                }
                drawPath(path, if (ch == 1) Palette.ch1 else Palette.ch2, style = Stroke(width = 1.5.dp.toPx()))
            }
        }
        val f = p?.measurements?.get(1)?.get(Measurement.FREQ)
        val vpp = p?.measurements?.get(1)?.get(Measurement.VPP)
        Text(
            listOfNotNull(f?.let { Units.format(it, "Hz", 4) }, vpp?.let { Units.format(it, "Vpp", 3) }).joinToString("  "),
            color = Palette.ch1,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            modifier = Modifier.align(Alignment.TopStart).padding(3.dp),
        )
    }
}
