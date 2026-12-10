@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.analysis.CheckKind
import org.openosc.core.analysis.CheckResult
import org.openosc.core.analysis.CheckSetup
import org.openosc.core.analysis.Checks
import org.openosc.core.analysis.LogicFamily
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.analysis.Verdict
import org.openosc.core.model.Sweep
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scope.Units

fun verdictColor(v: Verdict): Color = when (v) {
    Verdict.GOOD -> Palette.ok
    Verdict.WARN -> Palette.warn
    Verdict.BAD -> Palette.bad
    Verdict.INFO -> Palette.text
}

/** Applies a guided check's setup to CH1 and the trigger. */
private fun applyCheckSetup(e: ScopeEngine, s: CheckSetup) {
    e.setChannelEnabled(1, true)
    e.setCoupling(1, s.ac)
    // One-channel checks: CH2 off halves the data per frame (faster over Bluetooth) and clears the plot.
    if (!s.both && s.ch2 == null) e.setChannelEnabled(2, false)
    if (s.auto) {
        e.autoSetup()
        return
    }
    e.setChannelScale(1, s.voltsPerDiv)
    // AC signals sit in the middle; DC logic starts three divisions below the centre.
    e.setChannelOffset(1, s.offset ?: if (s.ac) 0.0 else -3 * s.voltsPerDiv)
    if (s.both) {
        e.setChannelEnabled(2, true)
        e.setCoupling(2, s.ac)
        e.setChannelScale(2, s.voltsPerDiv)
        e.setChannelOffset(2, s.offset ?: if (s.ac) 0.0 else -3 * s.voltsPerDiv)
    }
    s.ch2?.let { c ->
        e.setChannelEnabled(2, true)
        e.setCoupling(2, c.ac)
        e.setChannelScale(2, c.voltsPerDiv)
        e.setChannelOffset(2, c.offset)
    }
    // A single capture at a slow time base must not turn into roll mode.
    if (s.single && s.secondsPerDiv >= 0.05) e.setRoll(false)
    e.setTimeScale(s.secondsPerDiv)
    e.setTriggerMode("EDGE")
    e.setTriggerSource(1)
    e.setTriggerSlope(s.triggerRising)
    e.setTriggerLevel(s.triggerLevel)
    e.setTriggerPosition(s.triggerPositionPercent)
    if (s.single) {
        e.single()
    } else {
        e.setSweep(if (s.normal) Sweep.NORMAL else Sweep.AUTO)
        e.run()
    }
}

/**
 * Guided checks on the scope tab: one tap sets the scope up for a common job, and the phone
 * turns each frame's measurements into a plain verdict.
 */
@Composable
fun ChecksPanel(vm: AppViewModel, p: ProcessedFrame?, onClose: () -> Unit) {
    val engine by vm.engine.collectAsState()
    val e = engine ?: return
    val status by e.status.collectAsState()
    var kind by rememberSaveable { mutableStateOf<CheckKind?>(null) }
    var nominalText by rememberSaveable { mutableStateOf("") }
    var family by rememberSaveable { mutableStateOf(LogicFamily.LVCMOS33) }
    var armed by remember { mutableStateOf(false) }
    val connection by vm.connection.collectAsState()
    val demo = (connection as? org.openosc.android.Connection.Connected)?.demo == true
    // The demo puts its 1 µF capacitor behind R on CH1 for the step check; take it off again on leaving.
    var demoRc by remember { mutableStateOf(false) }
    var demoCar by remember { mutableStateOf<String?>(null) }
    // The demo lamp or I²C bus on CH1.
    var demoSignal by remember { mutableStateOf<String?>(null) }
    DisposableEffect(e) {
        onDispose {
            vm.lastCheck.value = null
            if (demoRc) e.command("DEMO:PART OFF")
            if (demoCar != null) e.command("DEMO:CAR OFF")
            if (demoSignal != null) {
                e.command("DEMO:LIGHT OFF")
                e.command("DEMO:I2C OFF")
                e.command("DEMO:RAILS OFF")
                e.command("DEMO:MAINS OFF")
                e.command("DEMO:MOTOR OFF")
                e.command("DEMO:COIL OFF")
                e.command("DEMO:BATTERY OFF")
                e.command("DEMO:SMPS OFF")
                e.command("DEMO:POT OFF")
                e.command("DEMO:AMP OFF")
            }
        }
    }

    Panel("Guided checks", onClose) {
        val k = kind
        val nominal = Units.parse(nominalText)
        val rails = org.openosc.core.analysis.PowerUp.parseRails(nominalText)
        // The mains check's field holds the transformer's ratio, such as 230/12.
        val setupNominal = when (k) {
            CheckKind.MAINS -> org.openosc.core.analysis.MainsQuality.parseRatio(nominalText)
            // The battery check's field is "load/voltage": the voltage sets V/div.
            CheckKind.BATTERY -> org.openosc.core.analysis.BatteryIr.parse(nominalText).second
            // The switch-mode check's field is "input/output": the input sets V/div and the trigger.
            CheckKind.SWITCHER -> org.openosc.core.analysis.SwitchNode.parse(nominalText).first
            else -> nominal
        }
        // The verdict comes first, so it stays in view in the short panel while measuring.
        if (k != null && armed) {
            val m = p?.measurements?.get(1)
            val result: CheckResult = when (k) {
                CheckKind.RIPPLE -> Checks.ripple(m, nominal)
                CheckKind.PWM -> Checks.pwm(m)
                CheckKind.OSCILLATOR -> Checks.oscillator(m, nominal, p?.insight?.takeIf { it.channel == 1 })
                CheckKind.LOGIC -> Checks.logic(m, family)
                CheckKind.I2C -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominal, family) { org.openosc.core.analysis.I2cBus.check(t?.samples(), t?.dt ?: 0.0, nominal, family.supply) }
                }
                CheckKind.STEP -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominal) { Checks.stepResult(t?.let { Checks.stepFit(it.samples(), it.dt) }, nominal) }
                }
                CheckKind.CABLE -> {
                    val t = p?.traces?.get(1)
                    val avg = remember(nominal) { org.openosc.core.analysis.TdrCheck.Averager() }
                    remember(p, nominal) { org.openosc.core.analysis.TdrCheck.check(t?.samples(), t?.dt ?: 0.0, nominal, avg) }
                }
                CheckKind.INJECTOR -> {
                    val t = p?.traces?.get(1)
                    remember(p) { org.openosc.core.analysis.CarSensors.injector(t?.samples(), t?.dt ?: 0.0) }
                }
                CheckKind.IGNITION -> {
                    val t = p?.traces?.get(1)
                    remember(p) { org.openosc.core.analysis.Ignition.check(t?.samples(), t?.dt ?: 0.0) }
                }
                CheckKind.CAMCRANK -> {
                    val a = p?.traces?.get(1)
                    val b = p?.traces?.get(2)
                    remember(p, nominal) { org.openosc.core.analysis.CamCrank.check(a?.samples(), b?.samples(), a?.dt ?: 0.0, nominal) }
                }
                CheckKind.LAMBDA -> {
                    val t = p?.traces?.get(1)
                    remember(p) { org.openosc.core.analysis.CarSensors.lambda(t?.samples(), t?.dt ?: 0.0) }
                }
                CheckKind.LIGHT -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominal) { org.openosc.core.analysis.LightFlicker.check(t?.samples(), t?.dt ?: 0.0, nominal) }
                }
                CheckKind.SPEED -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominal) { org.openosc.core.analysis.SpeedCheck.check(t?.samples(), t?.dt ?: 0.0, nominal?.toInt()) }
                }
                CheckKind.CHARGING -> {
                    val t = p?.traces?.get(1)
                    remember(p) { org.openosc.core.analysis.CarChecks.charging(t?.samples(), t?.dt ?: 0.0) }
                }
                CheckKind.CRANKING -> {
                    val captured = status?.stopped == true
                    val t = p?.traces?.get(1)
                    remember(p, captured, nominal) {
                        if (!captured) {
                            CheckResult("Armed: crank the engine (the capture starts on the dip).", Verdict.INFO, emptyList())
                        } else {
                            org.openosc.core.analysis.CarChecks.cranking(t?.samples(), t?.dt ?: 0.0, nominal?.toInt())
                        }
                    }
                }
                CheckKind.BATTERY -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominalText) {
                        org.openosc.core.analysis.BatteryIr.check(t?.samples(), t?.dt ?: 0.0, org.openosc.core.analysis.BatteryIr.parse(nominalText).first)
                    }
                }
                CheckKind.AMP -> {
                    val a = p?.traces?.get(1)
                    val b = p?.traces?.get(2)
                    val dc = e.settings.value?.channel(2)?.acCoupled != true
                    remember(p, dc) { org.openosc.core.analysis.AmpDistortion.check(a?.samples(), b?.samples(), a?.dt ?: 0.0, dc) }
                }
                CheckKind.POT -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominal) { org.openosc.core.analysis.PotSweep.check(t?.samples(), t?.dt ?: 0.0, nominal) }
                }
                CheckKind.SWITCHER -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominalText) {
                        val (vin, vout) = org.openosc.core.analysis.SwitchNode.parse(nominalText)
                        org.openosc.core.analysis.SwitchNode.check(t?.samples(), t?.dt ?: 0.0, vin, vout)
                    }
                }
                CheckKind.COIL -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominalText) {
                        val (shunt, supply) = org.openosc.core.analysis.CoilSaturation.parse(nominalText)
                        org.openosc.core.analysis.CoilSaturation.check(t?.samples(), t?.dt ?: 0.0, shunt, supply)
                    }
                }
                CheckKind.MOTOR -> {
                    val a = p?.traces?.get(1)
                    val b = p?.traces?.get(2)
                    remember(p, nominal) { org.openosc.core.analysis.MotorCheck.check(a?.samples(), b?.samples(), a?.dt ?: 0.0, nominal?.toInt()) }
                }
                CheckKind.MAINS -> {
                    val t = p?.traces?.get(1)
                    remember(p, nominalText) { org.openosc.core.analysis.MainsQuality.check(t?.samples(), t?.dt ?: 0.0, setupNominal) }
                }
                CheckKind.POWERUP -> {
                    val captured = status?.stopped == true
                    val a = p?.traces?.get(1)
                    val b = p?.traces?.get(2)
                    remember(p, captured, nominalText) {
                        if (!captured || a == null) {
                            CheckResult("Armed: switch the board on (the capture starts as CH1 rises).", Verdict.INFO, emptyList())
                        } else {
                            org.openosc.core.analysis.PowerUp.check(a.samples(), b?.samples(), a.t0, a.dt, rails)
                        }
                    }
                }
                CheckKind.BOUNCE -> {
                    val captured = status?.stopped == true
                    val t = p?.traces?.get(1)
                    val b = if (captured && t != null) Checks.bounce(t.samples(), t.t0, t.dt, family.supply / 2, family.supply) else null
                    Checks.bounceResult(b, captured)
                }
            }
            LaunchedEffect(result) { vm.lastCheck.value = k.title to result }
            Text(k.title, color = Palette.textDim, fontSize = 12.sp)
            CheckResultView(result)
            Row {
                if (k == CheckKind.BOUNCE || k == CheckKind.CRANKING || k == CheckKind.POWERUP) {
                    ActionButton("Re-arm", Palette.ok) { e.single() }
                } else {
                    ActionButton("Set up again") { applyCheckSetup(e, Checks.setup(k, setupNominal, family, rails)) }
                }
                ActionButton("Other check") {
                    armed = false
                    vm.lastCheck.value = null
                }
            }
            return@Panel
        }
        val pick: (CheckKind) -> Unit = { c ->
            // The field means something else for each check (cylinders, velocity factor, dark level).
            if (c != kind) nominalText = ""
            kind = c
            armed = false
            // The previous check's demo part, car or lamp would cover the new one's signal.
            if (demoRc) e.command("DEMO:PART OFF")
            if (demoCar != null) e.command("DEMO:CAR OFF")
            if (demoSignal != null) {
                e.command("DEMO:LIGHT OFF")
                e.command("DEMO:I2C OFF")
                e.command("DEMO:RAILS OFF")
                e.command("DEMO:MAINS OFF")
                e.command("DEMO:MOTOR OFF")
                e.command("DEMO:COIL OFF")
                e.command("DEMO:BATTERY OFF")
                e.command("DEMO:SMPS OFF")
                e.command("DEMO:POT OFF")
                e.command("DEMO:AMP OFF")
            }
            demoRc = false
            demoCar = null
            demoSignal = null
        }
        // In groups, so the list stays easy to scan.
        for ((group, kinds) in CheckKind.entries.groupBy { it.group }.toSortedMap()) {
            Text(group.label, color = Palette.textDim, fontSize = 12.sp)
            FlowRow {
                for (c in kinds) Choice(c.title, c == kind) { pick(c) }
            }
        }
        if (k == null) {
            Text("Pick a job: the scope is set up for it and every frame gets a verdict.", color = Palette.textDim, fontSize = 12.sp)
            return@Panel
        }
        Text(k.hint, color = Palette.textDim, fontSize = 12.sp)
        if (k == CheckKind.RIPPLE || k == CheckKind.OSCILLATOR || k == CheckKind.STEP || k == CheckKind.CRANKING || k == CheckKind.SPEED || k == CheckKind.CABLE || k == CheckKind.LIGHT || k == CheckKind.I2C || k == CheckKind.POWERUP || k == CheckKind.MAINS || k == CheckKind.MOTOR || k == CheckKind.COIL || k == CheckKind.BATTERY || k == CheckKind.SWITCHER || k == CheckKind.CAMCRANK || k == CheckKind.POT || k == CheckKind.AMP) {
            OutlinedTextField(
                value = nominalText,
                onValueChange = { nominalText = it },
                label = {
                    Text(
                        when (k) {
                            CheckKind.RIPPLE -> "Nominal DC voltage, e.g. 12"
                            CheckKind.OSCILLATOR -> "Nominal frequency, e.g. 16M or 32.768k"
                            CheckKind.CRANKING -> "Cylinders (optional), e.g. 4"
                            CheckKind.SPEED -> "Pulses per revolution (not needed for a 60−2 wheel)"
                            CheckKind.CABLE -> "Velocity factor (0.66 coax, 0.82 foam coax, 0.65 twisted pair)"
                            CheckKind.I2C -> "Pull-up resistor (optional), e.g. 4.7k"
                            CheckKind.POWERUP -> "Rail voltages (optional), e.g. 3.3/1.8"
                            CheckKind.MAINS -> "Transformer ratio, mains over secondary, e.g. 230/12"
                            CheckKind.MOTOR -> "Magnet poles, e.g. 14 (12N14P)"
                            CheckKind.COIL -> "Shunt and supply, e.g. 0.1/12"
                            CheckKind.BATTERY -> "Load resistor and battery voltage, e.g. 2.2/3.7"
                            CheckKind.SWITCHER -> "Input and output voltage, e.g. 12/5"
                            CheckKind.POT -> "Supply voltage, e.g. 5"
                            CheckKind.AMP -> "Output peak voltage, e.g. 6 (sets CH2's V/div)"
                            CheckKind.CAMCRANK -> "Known-good angle of the cam's rising edge, ° after the gap (optional)"
                            CheckKind.LIGHT -> "Dark level in volts (optional), if the covered sensor does not read 0 V"
                            else -> "Resistor (optional), e.g. 10k: gives C = τ/R"
                        },
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (demo && (k == CheckKind.CHARGING || k == CheckKind.CRANKING || k == CheckKind.SPEED || k == CheckKind.INJECTOR || k == CheckKind.IGNITION || k == CheckKind.CAMCRANK || k == CheckKind.LAMBDA)) {
            val options = when (k) {
                CheckKind.CHARGING -> listOf("REST", "RUN", "DIODE")
                CheckKind.CRANKING -> listOf("CRANK")
                CheckKind.INJECTOR -> listOf("INJECTOR", "INJWEAK")
                CheckKind.IGNITION -> listOf("IGNITION", "IGNWEAK")
                CheckKind.CAMCRANK -> listOf("CAMCRANK", "CAMJUMP")
                CheckKind.LAMBDA -> listOf("LAMBDA", "LAZY")
                else -> listOf("WHEEL")
            }
            val names = mapOf(
                "REST" to "Engine off", "RUN" to "Running", "DIODE" to "Bad diode", "CRANK" to "A start, one weak cylinder",
                "WHEEL" to "Crankshaft sensor at idle", "INJECTOR" to "Good injector", "INJWEAK" to "Shorted turns",
                "IGNITION" to "Good coil", "IGNWEAK" to "Coil with shorted turns",
                "CAMCRANK" to "Timing right (cam rises at 40°)", "CAMJUMP" to "Belt jumped two teeth",
                "LAMBDA" to "Good sensor", "LAZY" to "Lazy sensor",
            )
            ChoiceRow("Demo car", options, demoCar ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoCar = m
                e.command("DEMO:CAR $m")
            }
        }
        if (demo && k == CheckKind.LIGHT) {
            val names = mapOf("STEADY" to "Good LED lamp", "CHEAP" to "Cheap LED lamp", "PWM" to "PWM dimmer")
            ChoiceRow("Demo lamp", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:LIGHT $m")
            }
        }
        if (demo && k == CheckKind.I2C) {
            val names = mapOf("10000" to "10 kΩ pull-ups", "2200" to "2.2 kΩ pull-ups", "1000" to "1 kΩ pull-ups")
            ChoiceRow("Demo bus (100 kHz, 200 pF)", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:I2C $m")
            }
        }
        if (k == CheckKind.COIL) {
            val gen by vm.generator.collectAsState()
            ActionButton("Generator: 1 kHz pulses, 3 % duty") {
                gen?.let { g ->
                    g.setShape(org.openosc.core.gen.GenShape.SQUARE)
                    g.setFrequency(1000.0)
                    g.setDuty(3.0)
                    g.setOutput(true)
                }
            }
            Text(
                "30 µs pulses. Start with the supply low and a short pulse; raise them until the ramp bends. " +
                    "The MOSFET, the shunt and the supply must take the peak current.",
                color = Palette.textDim, fontSize = 12.sp,
            )
            if (demo) {
                val names = mapOf("GOOD" to "Coil that holds", "SAT" to "Coil that saturates")
                ChoiceRow("Demo 100 µH coil on 12 V, 0.1 Ω shunt", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                    demoSignal = m
                    e.command("DEMO:COIL $m")
                }
            }
        }
        if (k == CheckKind.AMP) {
            val gen by vm.generator.collectAsState()
            ActionButton("Generator: 1 kHz sine") {
                gen?.let { g ->
                    g.setShape(org.openosc.core.gen.GenShape.SINE)
                    g.setFrequency(1000.0)
                    g.setOutput(true)
                }
            }
            if (demo) {
                val names = mapOf("GOOD" to "Clean amplifier", "XOVER" to "Bias too low", "CLIP" to "Clipping", "DC" to "DC on the output")
                ChoiceRow("Demo amplifier (6×) on CH2", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                    demoSignal = m
                    e.command("DEMO:AMP $m")
                }
            }
        }
        if (demo && k == CheckKind.POT) {
            val names = mapOf("GOOD" to "Good track", "WORN" to "Worn track")
            ChoiceRow("Demo throttle sensor, swept every 4 s", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:POT $m")
            }
        }
        if (demo && k == CheckKind.SWITCHER) {
            val names = mapOf("GOOD" to "Steady (CCM)", "DCM" to "Light load (DCM)", "SKIP" to "Skips pulses", "LOOP" to "Loop oscillates")
            ChoiceRow("Demo 12 → 5 V buck at 500 kHz", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:SMPS $m")
            }
        }
        if (demo && k == CheckKind.BATTERY) {
            ChoiceRow("Demo 18650 cell", listOf("ON"), demoSignal ?: "", { "2.2 Ω load switched on and off" }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:BATTERY $m")
            }
        }
        if (demo && k == CheckKind.MOTOR) {
            val names = mapOf("GOOD" to "Healthy motor", "SHORT" to "Shorted turn")
            ChoiceRow("Demo motor (14 poles, 3000 rpm)", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:MOTOR $m")
            }
        }
        if (demo && k == CheckKind.MAINS) {
            val names = mapOf("CLEAN" to "Clean mains", "FLAT" to "Flat-topped", "BAD" to "Distorted, low frequency")
            ChoiceRow("Demo 230/12 V transformer", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:MAINS $m")
            }
        }
        if (demo && k == CheckKind.POWERUP) {
            val names = mapOf("GOOD" to "Good board", "DIP" to "Load starts too early", "OVER" to "Ringing 1.8 V regulator")
            ChoiceRow("Demo board (3.3 and 1.8 V)", names.keys.toList(), demoSignal ?: "", { names[it] ?: it }, Palette.ok) { m ->
                demoSignal = m
                e.command("DEMO:RAILS $m")
            }
        }
        if (k == CheckKind.LOGIC || k == CheckKind.BOUNCE || k == CheckKind.I2C) {
            ChoiceRow(null, LogicFamily.entries, family, { it.label }) { family = it }
        }
        if (k == CheckKind.STEP || k == CheckKind.CABLE) {
            val gen by vm.generator.collectAsState()
            val hz = if (k == CheckKind.STEP) 100.0 else 100e3
            ActionButton(if (k == CheckKind.STEP) "Generator: 100 Hz square" else "Generator: 100 kHz square") {
                gen?.let { g ->
                    g.setShape(org.openosc.core.gen.GenShape.SQUARE)
                    g.setFrequency(hz)
                    g.setOutput(true)
                }
                if (demo) {
                    e.command(if (k == CheckKind.STEP) "DEMO:PART CAP,${(nominal ?: 1000.0).coerceIn(10.0, 1e6).toInt()}" else "DEMO:PART CABLE")
                    demoRc = true
                }
            }
            if (demo) {
                Text(
                    if (k == CheckKind.STEP) "Demo: a 1 µF capacitor behind R (1 kΩ if empty) sits on CH1." else "Demo: 30 m of open-ended 50 Ω coax on CH1.",
                    color = Palette.textDim, fontSize = 12.sp,
                )
            }
        }
        ActionButton(if (k == CheckKind.BOUNCE || k == CheckKind.CRANKING || k == CheckKind.POWERUP) "Arm" else "Set up the scope", Palette.ok) {
            applyCheckSetup(e, Checks.setup(k, setupNominal, family, rails))
            armed = true
        }
    }
}

@Composable
fun CheckResultView(r: CheckResult) {
    Column(Modifier.padding(top = 4.dp)) {
        Text(r.summary, color = verdictColor(r.verdict), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        for (line in r.lines) {
            Row {
                Text(line.label, color = Palette.textDim, fontSize = 12.sp, modifier = Modifier.width(130.dp))
                Text(line.value, color = verdictColor(line.verdict), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
        }
    }
}
