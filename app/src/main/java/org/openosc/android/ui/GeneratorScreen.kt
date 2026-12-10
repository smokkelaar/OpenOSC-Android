@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.gen.GenShape
import org.openosc.core.gen.GeneratorControl
import org.openosc.core.gen.ServoTester
import org.openosc.core.scope.Units

@Composable
fun GeneratorScreen(vm: AppViewModel) {
    val generator by vm.generator.collectAsState()
    val g = generator ?: return
    val engine by vm.engine.collectAsState()
    val info = collectOrNull(engine?.info)
    val st by g.state.collectAsState()
    val sweep by g.sweep.collectAsState()
    var freqText by remember { mutableStateOf("") }
    var f1 by remember { mutableStateOf("20") }
    var f2 by remember { mutableStateOf("20k") }
    var seconds by remember { mutableStateOf(10.0) }
    var logSweep by remember { mutableStateOf(true) }
    var repeat by remember { mutableStateOf(false) }

    LaunchedEffect(g) { g.refresh() }

    val model = info?.model ?: ""
    val volts by g.hasAmplitude.collectAsState()
    val hasAmplitude = volts ?: !model.contains("703")
    val refused by g.message.collectAsState()

    Column(Modifier.fillMaxSize().background(Palette.background).verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ScreenHeader("Signal generator", vm)

        Row(
            Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(14.dp)).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(st.shape.label, color = Palette.textDim, fontSize = 14.sp)
                Text(Units.format(st.frequency, "Hz", 5), color = Palette.accent, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 40.sp)
                val extra = listOfNotNull(
                    st.amplitude?.let { "Amplitude ${Units.format(it, "V", 3)}" },
                    st.duty?.takeIf { st.shape == GenShape.SQUARE }?.let { "Duty ${"%.0f".format(it)} %" },
                ).joinToString("   ")
                if (extra.isNotEmpty()) Text(extra, color = Palette.text, fontSize = 13.sp)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (st.output) "OUTPUT ON" else "Output off", color = if (st.output) Palette.ok else Palette.textDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Switch(checked = st.output, onCheckedChange = { g.setOutput(it) })
            }
        }

        refused?.let { Text(it, color = Palette.warn, fontSize = 13.sp) }

        ChoiceRow("Waveform", GenShape.entries.filter { it != GenShape.ARB }, st.shape, { it.label }) { g.setShape(it) }
        if (st.shape == GenShape.ARB) Text("Playing the arbitrary waveform loaded below.", color = Palette.textDim, fontSize = 12.sp)

        SectionTitle("Frequency")
        Stepper("1-2-5", Units.format(st.frequency, "Hz", 4), Palette.accent, onMinus = { g.setFrequency(Units.step125(st.frequency, -1).coerceAtLeast(0.1)) }, onPlus = { g.setFrequency(Units.step125(st.frequency, +1)) })
        Stepper("Fine ±1 %", Units.format(st.frequency, "Hz", 5), Palette.accent, onMinus = { g.setFrequency(st.frequency * 0.99) }, onPlus = { g.setFrequency(st.frequency * 1.01) })
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = freqText,
                onValueChange = { freqText = it },
                label = { Text("Type a frequency, e.g. 1.5k") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { Units.parse(freqText)?.let { g.setFrequency(it) } }),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            ActionButton("Set") { Units.parse(freqText)?.let { g.setFrequency(it) } }
        }
        FlowRow {
            for (f in listOf(50.0, 440.0, 1e3, 10e3, 100e3)) Choice(Units.format(f, "Hz", 3), false) { g.setFrequency(f) }
        }

        if (hasAmplitude) {
            val amp = st.amplitude ?: 1.0
            Stepper("Amplitude", Units.format(amp, "V", 3), onMinus = { g.setAmplitude((amp - 0.1).coerceAtLeast(0.0)) }, onPlus = { g.setAmplitude(amp + 0.1) })
        } else {
            ChoiceRow("Output level", listOf("DED", "LOW", "HIGH", "CUST"), st.level ?: "DED", { mapOf("DED" to "Default", "LOW" to "Low", "HIGH" to "High", "CUST" to "Custom")[it] ?: it }) {
                g.setLevelProfile(it)
            }
            Text("The ZT703S sets its level with DAC presets (custom codes are set on the meter); read the result on the scope.", color = Palette.textDim, fontSize = 12.sp)
        }
        if (st.shape == GenShape.SQUARE) {
            val duty = st.duty ?: 50.0
            Stepper("Duty cycle", "%.0f %%".format(duty), onMinus = { g.setDuty((duty - 5).coerceAtLeast(1.0)) }, onPlus = { g.setDuty((duty + 5).coerceAtMost(99.0)) })
        }

        SectionTitle("Arbitrary waveform")
        ArbEditor(vm, g, model)

        SectionTitle("Component tester")
        ComponentTester(vm, g)

        SectionTitle("Servo and ESC tester")
        ServoTesterSection(vm, g)

        SectionTitle("Frequency sweep from the phone")
        Text(
            "The phone steps the generator through a range while you watch the response on the scope (filters, speakers, resonances). For a measured gain and phase plot use the Bode tab.",
            color = Palette.textDim,
            fontSize = 12.sp,
        )
        Row {
            OutlinedTextField(value = f1, onValueChange = { f1 = it }, label = { Text("From") }, singleLine = true, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(value = f2, onValueChange = { f2 = it }, label = { Text("To") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        ChoiceRow("Duration", listOf(5.0, 10.0, 30.0, 60.0), seconds, { "${it.toInt()} s" }) { seconds = it }
        SwitchRow("Logarithmic steps", logSweep) { logSweep = it }
        SwitchRow("Repeat until stopped", repeat) { repeat = it }
        val s = sweep
        if (s != null) {
            LinearProgressIndicator(progress = { s.step.toFloat() / s.steps }, modifier = Modifier.fillMaxWidth())
            Text("Step ${s.step} of ${s.steps}: ${Units.format(s.frequency, "Hz", 4)}", color = Palette.text, fontFamily = FontFamily.Monospace)
            ActionButton("Stop sweep", Palette.bad) { g.stopSweep() }
        } else {
            val a = Units.parse(f1)
            val b = Units.parse(f2)
            ActionButton("Start sweep") {
                if (a != null && b != null && a > 0 && b > 0) g.startSweep(a, b, seconds, steps = (seconds * 10).toInt().coerceIn(20, 400), log = logSweep, repeat = repeat)
            }
            if (a == null || b == null) Text("Enter both frequencies, for example 20 and 20k.", color = Palette.warn, fontSize = 12.sp)
        }
    }
}

/**
 * RC servo and ESC tester: the generator plays a pulse table whose width follows the
 * repetition frequency, so the slider moves the servo without gaps in the pulses.
 */
@Composable
private fun ServoTesterSection(vm: AppViewModel, g: GeneratorControl) {
    val st by g.state.collectAsState()
    val sweeping by g.servoSweep.collectAsState()
    val connection by vm.connection.collectAsState()
    val demo = (connection as? org.openosc.android.Connection.Connected)?.demo == true
    var started by remember { mutableStateOf(false) }
    Text(
        "Signal to the servo's signal wire, the generator's ground to its ground, power from the servo's own battery or BEC. 3.3 V pulses, which most servos and ESCs take. An ESC arms at 1.0 ms (throttle off).",
        color = Palette.textDim,
        fontSize = 12.sp,
    )
    if (!started || st.shape != GenShape.ARB || !st.output) {
        Row {
            ActionButton("Start at 1.5 ms (centre)") {
                g.startServo(ServoTester.CENTRE)
                started = true
                if (demo) vm.engine.value?.command("DEMO:PART THRU")
            }
            ActionButton("Start at 1.0 ms (ESC)") {
                g.startServo(1.0e-3)
                started = true
                if (demo) vm.engine.value?.command("DEMO:PART THRU")
            }
        }
        if (demo) Text("Demo: the pulses show on CH1 and CH2; the PWM check on the scope reads the position.", color = Palette.textDim, fontSize = 12.sp)
        return
    }
    val width = ServoTester.widthAt(st.frequency)
    Text(
        "%.3f ms   %+d %%   frame %.1f ms".format(width * 1e3, ServoTester.position(width), 1e3 / st.frequency),
        color = Palette.text,
        fontFamily = FontFamily.Monospace,
        fontSize = 18.sp,
    )
    Slider(
        value = (width * 1e3).toFloat().coerceIn(0.8f, 2.2f),
        onValueChange = {
            g.stopServoSweep()
            g.setFrequencyFast(ServoTester.frequencyFor(it / 1e3))
        },
        valueRange = (ServoTester.MIN_WIDTH * 1e3).toFloat()..(ServoTester.MAX_WIDTH * 1e3).toFloat(),
        colors = SliderDefaults.colors(thumbColor = Palette.accent, activeTrackColor = Palette.accent),
        modifier = Modifier.fillMaxWidth(),
    )
    Row {
        for (w in listOf(1.0, 1.5, 2.0)) {
            ActionButton("%.1f ms".format(w)) {
                g.stopServoSweep()
                g.setFrequencyFast(ServoTester.frequencyFor(w * 1e-3))
            }
        }
    }
    SwitchRow("Sweep 1–2 ms (a full swing every 4 s)", sweeping) { if (it) g.startServoSweep() else g.stopServoSweep() }
    ActionButton("Stop the pulses", Palette.bad) {
        g.stopServoSweep()
        g.setOutput(false)
        started = false
        if (demo) vm.engine.value?.command("DEMO:PART OFF")
    }
}
