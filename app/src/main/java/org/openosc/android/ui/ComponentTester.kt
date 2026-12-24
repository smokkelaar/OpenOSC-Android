@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.Connection
import org.openosc.core.analysis.ComponentAverager
import org.openosc.core.analysis.ComponentKind
import org.openosc.core.analysis.ComponentReport
import org.openosc.core.analysis.CurveTracer
import org.openosc.core.dsp.Measurement
import org.openosc.core.gen.GenShape
import org.openosc.core.gen.GeneratorControl
import org.openosc.core.model.Sweep
import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.ln

private val SENSE_OHMS = listOf(100.0, 1_000.0, 10_000.0)
private val TEST_FREQUENCIES = listOf(50.0, 100.0, 1_000.0)
private val DEMO_PARTS = listOf("RES" to "1 kΩ resistor", "CAP" to "1 µF capacitor", "IND" to "100 mH coil", "DIODE" to "Silicon diode")

/** Smallest 1-2-5 time base that shows at least four periods on the 10-division screen. */
private fun timeScaleFor(f: Double): Double {
    val target = 4.0 / (f * 10)
    var s = 1e-6
    while (s < target) s = Units.step125(s, +1)
    return s
}

/**
 * Component tester: the generator drives a sine through a known resistor into the part, the
 * scope watches both ends, and the phone draws the V–I curve and names the part with its value.
 */
@Composable
fun ComponentTester(vm: AppViewModel, g: GeneratorControl) {
    val engine by vm.engine.collectAsState()
    val connection by vm.connection.collectAsState()
    val demo = (connection as? Connection.Connected)?.demo == true
    val processed by vm.processed.collectAsState()
    val st by g.state.collectAsState()
    var sense by remember { mutableStateOf(1_000.0) }
    var testFreq by remember { mutableStateOf(100.0) }
    var demoPart by remember { mutableStateOf("CAP") }
    var active by remember { mutableStateOf(false) }
    var showWiring by remember { mutableStateOf(false) }
    val averager = remember { ComponentAverager(8) }

    LaunchedEffect(sense, testFreq, demoPart) { averager.clear() }

    fun setUp() {
        val e = engine ?: return
        g.setShape(GenShape.SINE)
        g.setFrequency(testFreq)
        g.setOutput(true)
        for (ch in 1..2) {
            e.setChannelEnabled(ch, true)
            e.setCoupling(ch, false)
            e.setChannelScale(ch, 1.0)
            e.setChannelOffset(ch, 0.0)
        }
        e.setTimeScale(timeScaleFor(testFreq))
        e.setTriggerMode("EDGE")
        e.setTriggerSource(2)
        e.setTriggerSlope(true)
        e.setTriggerLevel(1.65)
        e.setSweep(Sweep.AUTO)
        e.run()
        if (demo) e.command("DEMO:PART $demoPart,${sense.toInt()}")
        averager.clear()
        active = true
    }

    fun stop() {
        g.setOutput(false)
        if (demo) engine?.command("DEMO:PART OFF")
        active = false
    }

    val p = processed
    val a = p?.traces?.get(1)
    val b = p?.traces?.get(2)
    // The measured drive frequency when it agrees with the generator setting (DDS rounding).
    val measured = p?.measurements?.get(2)?.get(Measurement.FREQ)
    val freq = measured?.takeIf { abs(it / st.frequency - 1) < 0.05 } ?: st.frequency
    val usable = active && st.output && a != null && b != null && a.count == b.count && a.count >= 32
    val result: ComponentReport? = remember(p, sense, usable) {
        if (!usable) null else CurveTracer.analyzeNodes(a!!.samples(), b!!.samples(), a.dt, freq, sense)?.let { averager.add(it) }
    }
    val curve = remember(p, sense, usable) {
        if (!usable) null else CurveTracer.curve(a!!.samples(), b!!.samples(), sense)
    }

    Column {
        // While measuring, the curve and the verdict come first; the wiring note folds away.
        if (active) {
            CurvePlot(curve, Modifier.testTag("component-curve"))
            ResultCard(result, sense, freq, st.output)
            FlowRow(Modifier.padding(top = 6.dp)) {
                ActionButton("Stop", Palette.bad) { stop() }
                ActionButton("Set up again") { setUp() }
                ActionButton(if (showWiring) "Hide wiring" else "Wiring") { showWiring = !showWiring }
            }
        }
        if (!active || showWiring) {
            Text(
                "Wiring: generator output → sense resistor → part → COM. CH1 on the part (between the resistor and the part), CH2 on the generator output. " +
                    "The generator swings 0–3.3 V, so the part only sees forward voltage; put a 10 µF or larger capacitor in series with the output " +
                    "(CH2 after it) to test both directions, for zeners and back-to-back diodes. Test parts out of circuit and discharge capacitors first.",
                color = Palette.textDim,
                fontSize = 12.sp,
            )
        }
        ChoiceRow("Sense resistor", SENSE_OHMS, sense, { Units.format(it, "Ω", 3) }) {
            sense = it
            if (active && demo) engine?.command("DEMO:PART $demoPart,${it.toInt()}")
        }
        ChoiceRow("Test frequency", TEST_FREQUENCIES, testFreq, { Units.format(it, "Hz", 3) }) {
            testFreq = it
            if (active) {
                g.setFrequency(it)
                engine?.setTimeScale(timeScaleFor(it))
            }
        }
        if (demo) {
            SectionTitle("Demo part")
            FlowRow {
                for ((code, label) in DEMO_PARTS) Choice(label, code == demoPart) {
                    demoPart = code
                    if (active) engine?.command("DEMO:PART $code,${sense.toInt()}")
                }
            }
        }
        if (!active) ActionButton("Set up and start", Palette.ok) { setUp() }
    }
}

@Composable
private fun CurvePlot(curve: Pair<FloatArray, FloatArray>?, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(LocalScreen.current.chart(220.dp)).background(Palette.surfaceHigh, RoundedCornerShape(8.dp))) {
        Canvas(Modifier.fillMaxWidth().height(LocalScreen.current.chart(220.dp)).padding(8.dp)) {
            val (x, y) = curve ?: return@Canvas
            if (x.size < 2) return@Canvas
            var x0 = minOf(0f, x.min())
            var x1 = maxOf(0f, x.max())
            var y0 = minOf(0f, y.min())
            var y1 = maxOf(0f, y.max())
            if (x1 - x0 < 1e-3f) { x0 -= 0.5f; x1 += 0.5f }
            if (y1 - y0 < 1e-6f) { y0 -= 1e-4f; y1 += 1e-4f }
            val mx = (x1 - x0) * 0.08f
            val my = (y1 - y0) * 0.08f
            x0 -= mx; x1 += mx; y0 -= my; y1 += my
            fun px(v: Float) = (v - x0) / (x1 - x0) * size.width
            fun py(i: Float) = size.height - (i - y0) / (y1 - y0) * size.height
            // Zero axes.
            drawLine(Palette.gridStrong, Offset(px(0f), 0f), Offset(px(0f), size.height))
            drawLine(Palette.gridStrong, Offset(0f, py(0f)), Offset(size.width, py(0f)))
            val path = Path()
            path.moveTo(px(x[0]), py(y[0]))
            for (k in 1 until x.size) path.lineTo(px(x[k]), py(y[k]))
            drawPath(path, Palette.ok.copy(alpha = 0.9f), style = Stroke(width = 1.5.dp.toPx()))
        }
        val label = curve?.let { (x, y) ->
            if (x.isEmpty()) "" else "V ${Units.format(x.min().toDouble(), "V", 2)} … ${Units.format(x.max().toDouble(), "V", 2)}   " +
                "I ${Units.format(y.min().toDouble(), "A", 2)} … ${Units.format(y.max().toDouble(), "A", 2)}"
        } ?: "Waiting for the scope…"
        Text(label, color = Palette.textDim, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.align(Alignment.TopStart).padding(6.dp))
        Text("current ↑   voltage →", color = Palette.textDim, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp))
    }
}

@Composable
private fun ResultCard(r: ComponentReport?, sense: Double, freq: Double, output: Boolean) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).background(Palette.surface, RoundedCornerShape(14.dp)).padding(14.dp)) {
        if (!output) {
            Text("The generator output is off. Tap Set up again.", color = Palette.warn, fontSize = 13.sp)
            return@Column
        }
        if (r == null) {
            Text("Measuring…", color = Palette.textDim, fontSize = 13.sp)
            return@Column
        }
        val vf = r.forwardVoltage
        val title = when {
            r.kind == ComponentKind.DIODE && vf != null && vf > 1.4 -> "LED or diode string"
            else -> r.kind.label
        }
        Text(title, color = Palette.accent, fontWeight = FontWeight.Bold, fontSize = 26.sp)
        val main = when (r.kind) {
            ComponentKind.RESISTOR -> r.resistance?.let { Units.format(it, "Ω", 4) }
            ComponentKind.CAPACITOR -> r.capacitance?.let { Units.format(it, "F", 3) }
            ComponentKind.INDUCTOR -> r.inductance?.let { Units.format(it, "H", 3) }
            ComponentKind.DIODE, ComponentKind.ZENER, ComponentKind.NONLINEAR -> vf?.let { "Vf ≈ ${Units.format(it, "V", 3)}" }
            ComponentKind.SHORT -> r.impedance?.let { "≈ ${Units.format(it, "Ω", 2)}" }
            else -> null
        }
        main?.let { Text(it, color = Palette.text, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 34.sp) }
        val details = listOfNotNull(
            r.impedance?.takeIf { r.kind != ComponentKind.SHORT }?.let { "|Z| ${Units.format(it, "Ω", 3)} at ${Units.format(freq, "Hz", 3)}" },
            r.phaseDeg?.let { "phase ${"%+.1f".format(it)}°" },
            r.resistance?.takeIf { r.kind == ComponentKind.CAPACITOR || r.kind == ComponentKind.INDUCTOR }?.let { "series R ${Units.format(it, "Ω", 3)}" },
            "distortion ${"%.0f".format(r.nonlinearity * 100)} %",
        )
        Text(details.joinToString("   "), color = Palette.textDim, fontSize = 12.sp)
        val tip = when (r.kind) {
            ComponentKind.OPEN -> "No current flows: check the wiring, or pick a smaller sense resistor."
            ComponentKind.SHORT -> "Almost no voltage across the part: pick 100 Ω, or a higher test frequency for a large capacitor."
            ComponentKind.ZENER -> "Conducts both ways: a zener or a pair of diodes (needs the series capacitor for the negative half)."
            else -> null
        } ?: r.impedance?.takeIf { r.kind in setOf(ComponentKind.RESISTOR, ComponentKind.CAPACITOR, ComponentKind.INDUCTOR) }?.let { z ->
            // Best accuracy when the part and the sense resistor share the drive.
            val best = SENSE_OHMS.minBy { abs(ln(it / z)) }
            if (best != sense && abs(ln(sense / z)) > ln(5.0)) "For a better reading pick the ${Units.format(best, "Ω", 3)} sense resistor." else null
        }
        tip?.let { Text(it, color = Palette.warn, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
    }
}
