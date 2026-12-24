@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.meter.MeterView
import org.openosc.core.dmm.Conversion
import org.openosc.core.dmm.ConversionKind
import org.openosc.core.dmm.LevelReference
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.scope.Units

/** A number field that applies what is typed as soon as it is a number. */
@Composable
internal fun NumberField(label: String, value: Double?, modifier: Modifier = Modifier, optional: Boolean = false, onChange: (Double?) -> Unit) {
    var text by remember { mutableStateOf(value?.let { numberText(it) } ?: "") }
    val parsed = Units.parse(text)
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            val v = Units.parse(it)
            if (v != null || (optional && it.isBlank())) onChange(v)
        },
        label = { Text(label, maxLines = 1) },
        singleLine = true,
        isError = parsed == null && !(optional && text.isBlank()),
        modifier = modifier,
    )
}

private fun numberText(v: Double): String =
    java.math.BigDecimal(v).round(java.math.MathContext(7)).stripTrailingZeros().toPlainString()

/** The reading in another unit: temperature sensors on Ω, current loops, dB, clamps and scales. */
@Composable
fun ConversionSection(vm: AppViewModel, fn: MeterFunction?, mv: MeterView) {
    val opts by vm.assistant.options.collectAsState()
    val c = opts.conversion
    fun set(n: Conversion) = vm.setConversion(n)
    val kinds = ConversionKind.entries.filter { fn != null && fn in it.functions }
    if (kinds.size > 1) {
        val shown = if (c.kind in kinds) c.kind else ConversionKind.NONE
        ChoiceRow("Show the reading as", kinds, shown, { it.label }, Palette.ok) { k ->
            // A factor of 1 says nothing yet; a clamp of 10 mV/A is the common start.
            set(if (k == ConversionKind.LINEAR && c.factor == 1.0 && c.unit.isBlank() && fn == MeterFunction.VDC) c.copy(kind = k, factor = 100.0, unit = "A") else c.copy(kind = k))
        }
        if (shown != ConversionKind.NONE) {
            Text(shown.hint, color = Palette.textDim, fontSize = 12.sp)
            key(shown) { ConversionSettings(shown, c, mv, ::set) }
        }
    }
    if (mv.unit == "°C" || mv.unit == "°F") {
        SwitchRow("Temperatures in °F", opts.fahrenheit) { vm.setFahrenheit(it) }
    }
}

private data class LoopPreset(val label: String, val low: Double, val high: Double, val unit: String)

private val loopPresets = listOf(
    LoopPreset("0–100 %", 0.0, 100.0, "%"),
    LoopPreset("0–16 bar", 0.0, 16.0, "bar"),
    LoopPreset("0–100 psi", 0.0, 100.0, "psi"),
    LoopPreset("−40–100 °C", -40.0, 100.0, "°C"),
    LoopPreset("0–100 %RH", 0.0, 100.0, "%RH"),
    LoopPreset("0–60 Hz", 0.0, 60.0, "Hz"),
    LoopPreset("0–2000 ppm", 0.0, 2000.0, "ppm"),
)

private data class ClampPreset(val label: String, val factor: Double, val unit: String)

private val scalePresets = listOf(
    ClampPreset("Clamp 1 mV/A", 1000.0, "A"),
    ClampPreset("Clamp 10 mV/A", 100.0, "A"),
    ClampPreset("Clamp 100 mV/A", 10.0, "A"),
    ClampPreset("Shunt 75 mV/100 A", 100 / 0.075, "A"),
    ClampPreset("× 1000 (HV probe)", 1000.0, "V"),
)

@Composable
private fun ConversionSettings(kind: ConversionKind, c: Conversion, mv: MeterView, set: (Conversion) -> Unit) {
    // Fields hold their own text; a preset or button fills them anew.
    var fill by remember { mutableStateOf(0) }
    when (kind) {
        ConversionKind.NONE -> Unit
        ConversionKind.RTD -> {
            ChoiceRow("Sensor", listOf(100.0, 500.0, 1000.0, 2000.0), c.rtdOhms, { "Pt${it.toInt()}" }) {
                set(c.copy(rtdOhms = it))
                fill++
            }
            key(fill) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Ω at 0 °C", c.rtdOhms, Modifier.weight(1f)) { v -> if (v != null && v > 0) set(c.copy(rtdOhms = v)) }
                    NumberField("Leads, Ω", c.leadOhms, Modifier.weight(1f)) { v -> if (v != null) set(c.copy(leadOhms = v)) }
                }
            }
            val ohms = mv.reading?.value
            if (ohms != null && ohms < 20) ActionButton("Take this reading as the leads") {
                set(c.copy(leadOhms = ohms))
                fill++
            }
        }
        ConversionKind.NTC -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("Ω at 25 °C", c.ntcOhms, Modifier.weight(1f)) { v -> if (v != null && v > 0) set(c.copy(ntcOhms = v)) }
            NumberField("Beta, K", c.ntcBeta, Modifier.weight(1f)) { v -> if (v != null && v > 0) set(c.copy(ntcBeta = v)) }
        }
        ConversionKind.LOOP -> {
            FlowRow {
                for (p in loopPresets) Choice(p.label, c.loopLow == p.low && c.loopHigh == p.high && c.loopUnit == p.unit) {
                    set(c.copy(loopLow = p.low, loopHigh = p.high, loopUnit = p.unit))
                    fill++
                }
            }
            key(fill) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(if (c.loopFromZero) "At 0 mA" else "At 4 mA", c.loopLow, Modifier.weight(1f)) { v -> if (v != null) set(c.copy(loopLow = v)) }
                    NumberField("At 20 mA", c.loopHigh, Modifier.weight(1f)) { v -> if (v != null) set(c.copy(loopHigh = v)) }
                }
                UnitField(c.loopUnit) { set(c.copy(loopUnit = it)) }
            }
            SwitchRow("0–20 mA instead of 4–20 mA", c.loopFromZero) { set(c.copy(loopFromZero = it)) }
            SwitchRow("Square root (flow from a differential pressure)", c.loopSquareRoot) { set(c.copy(loopSquareRoot = it)) }
            if (!c.loopFromZero) SwitchRow("Name the NAMUR NE43 fault bands (≤ 3.6 mA, ≥ 21 mA)", c.loopNamur) { set(c.copy(loopNamur = it)) }
        }
        ConversionKind.LEVEL -> {
            ChoiceRow("Reference", LevelReference.entries, c.level, { it.label }) { set(c.copy(level = it)) }
            if (c.level == LevelReference.DBM) {
                ChoiceRow("Load", listOf(50.0, 75.0, 600.0), c.levelOhms, { "${it.toInt()} Ω" }) {
                    set(c.copy(levelOhms = it))
                    fill++
                }
                key(fill) { NumberField("Load, Ω", c.levelOhms, Modifier.fillMaxWidth()) { v -> if (v != null && v > 0) set(c.copy(levelOhms = v)) } }
            }
        }
        ConversionKind.LINEAR -> {
            FlowRow {
                for (p in scalePresets) Choice(p.label, c.factor == p.factor && c.unit == p.unit) {
                    set(c.copy(factor = p.factor, offset = 0.0, unit = p.unit))
                    fill++
                }
            }
            key(fill) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Factor", c.factor, Modifier.weight(1f)) { v -> if (v != null) set(c.copy(factor = v)) }
                    NumberField("Offset", c.offset, Modifier.weight(1f)) { v -> if (v != null) set(c.copy(offset = v)) }
                }
                UnitField(c.unit) { set(c.copy(unit = it)) }
            }
        }
        ConversionKind.CORRECT -> {
            val reads = mv.reading?.value
            key(fill) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Reads, °C", c.read1, Modifier.weight(1f)) { v -> if (v != null) set(c.copy(read1 = v)) }
                    NumberField("Is, °C", c.true1, Modifier.weight(1f)) { v -> if (v != null) set(c.copy(true1 = v)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Reads (2nd point)", c.read2, Modifier.weight(1f), optional = true) { set(c.copy(read2 = it)) }
                    NumberField("Is (2nd point)", c.true2, Modifier.weight(1f), optional = true) { set(c.copy(true2 = it)) }
                }
            }
            if (reads != null) FlowRow {
                ActionButton("Probe is in ice water") {
                    set(c.copy(read1 = reads, true1 = 0.0))
                    fill++
                }
                ActionButton("Probe is in boiling water") {
                    set(c.copy(read2 = reads, true2 = 100.0))
                    fill++
                }
            }
        }
    }
}

@Composable
private fun UnitField(unit: String, onChange: (String) -> Unit) {
    var text by remember { mutableStateOf(unit) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it.take(8)
            onChange(text.trim())
        },
        label = { Text("Unit") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(0.48f),
    )
}

/** A stopwatch worked by the reading: counts and times how often it is past a limit. */
@Composable
fun EventSection(vm: AppViewModel, unit: String) {
    val st by vm.assistant.events.collectAsState()
    val opts by vm.assistant.options.collectAsState()
    var limitText by rememberSaveable { mutableStateOf("") }
    var above by rememberSaveable { mutableStateOf(true) }
    SectionTitle("Count and time events")
    val s = st
    if (s == null) {
        Text(
            "Counts how often the reading passes a limit and how long it stays there: the run time of a pump, a relay that drops out, dips of a supply. Keeps running on the other tabs.",
            color = Palette.textDim,
            fontSize = 12.sp,
        )
        FlowRow {
            Choice("Above", above) { above = true }
            Choice("Below", !above) { above = false }
        }
        OutlinedTextField(
            value = limitText,
            onValueChange = { limitText = it },
            label = { Text("Limit" + if (unit.isBlank()) "" else ", $unit") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        SwitchRow("Alarm when an event begins", opts.eventAlarm) { v -> vm.assistant.update { it.copy(eventAlarm = v) } }
        val limit = Units.parse(limitText)
        ActionButton("Start counting", if (limit != null) Palette.ok else Palette.textDim) {
            if (limit != null) {
                vm.assistant.startEvents(limit, above)
                vm.meterNeeded(true)
            }
        }
        return
    }
    val running = vm.assistant.eventsRunning
    Column(Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(14.dp)).padding(14.dp)) {
        Text(
            if (!running) "Stopped" else if (s.active) "Event now" else "Waiting for the next event",
            color = if (running && s.active) Palette.bad else Palette.textDim,
            fontWeight = FontWeight.SemiBold,
        )
        Text("${s.count} events   ${duration(s.totalMs)} in total", color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 18.sp)
        for (e in s.events.takeLast(8).asReversed()) {
            val end = e.endMs
            Text(
                "${clock(e.startMs)}   ${if (end == null) "…" else duration(end - e.startMs)}   " + if (e.peak.isInfinite()) "OL" else Units.reading(e.peak, unit, 4),
                color = Palette.textDim,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        }
    }
    FlowRow {
        if (running) ActionButton("Stop", Palette.bad) { vm.assistant.stopEvents() }
        ActionButton("Clear") { vm.assistant.clearEvents() }
    }
}
