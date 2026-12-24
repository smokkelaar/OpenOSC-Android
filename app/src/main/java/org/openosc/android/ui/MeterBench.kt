@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.dmm.ESeries
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.dmm.ResistorCode
import org.openosc.core.dmm.SortResult
import org.openosc.core.dmm.ToleranceCheck
import org.openosc.core.scope.Units

/** The nearest standard values and the colour code of a measured resistor. */
@Composable
fun ResistorCard(ohms: Double) {
    Column(Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(14.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (series in listOf(ESeries.E24, ESeries.E96)) {
            val (v, dev) = series.nearest(ohms) ?: continue
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(series.label, color = Palette.textDim, fontSize = 12.sp, modifier = Modifier.width(80.dp))
                Text(Units.format(v, "Ω", 3), color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 15.sp, modifier = Modifier.width(90.dp))
                Text("%+.1f %%".format(dev), color = if (kotlin.math.abs(dev) <= series.tolerancePct) Palette.ok else Palette.warn, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                ResistorBands(v, if (series == ESeries.E24) 2 else 3)
            }
        }
    }
}

@Composable
private fun ResistorBands(ohms: Double, significant: Int) {
    val bands = ResistorCode.bands(ohms, significant) ?: return
    Row(
        Modifier.background(Color(0xFFD9C29A), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        bands.forEachIndexed { i, b ->
            if (i == bands.size - 1) Spacer(Modifier.width(4.dp))
            Box(Modifier.width(7.dp).height(22.dp).background(Color(b.argb)).border(0.5.dp, Color(0x55000000)))
        }
    }
}

/** Parts sorting: every settled reading gets PASS, LOW or HIGH against a nominal value. */
@Composable
fun SortSection(vm: AppViewModel, unit: String) {
    val opts by vm.assistant.options.collectAsState()
    val tally by vm.assistant.tally.collectAsState()
    var nominalText by rememberSaveable { mutableStateOf("") }
    var tolerance by rememberSaveable { mutableStateOf(5.0) }
    val sort = opts.sort

    SectionTitle("Sort parts")
    if (sort == null) {
        Text("Enter a nominal value and touch each part with the probes: the phone beeps and says good, low or high for every settled reading.", color = Palette.textDim, fontSize = 12.sp)
        OutlinedTextField(
            value = nominalText,
            onValueChange = { nominalText = it },
            label = { Text("Nominal value, e.g. 4k7 or 100n") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        ChoiceRow("Tolerance", listOf(1.0, 2.0, 5.0, 10.0, 20.0), tolerance, { "${it.toInt()} %" }) { tolerance = it }
        val nominal = Units.parse(nominalText)
        ActionButton("Start sorting", Palette.ok) {
            if (nominal != null && nominal > 0) vm.assistant.update { it.copy(sort = ToleranceCheck(nominal, tolerance)) }
        }
        return
    }
    val last = tally.last
    Column(
        Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(14.dp)).padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("${Units.reading(sort.nominal, unit, 4)} ± ${sort.tolerancePct.toInt()} %", color = Palette.textDim, fontSize = 13.sp)
        Text(
            last?.label ?: "Touch a part",
            color = when (last) {
                SortResult.PASS -> Palette.ok
                null -> Palette.textDim
                else -> Palette.bad
            },
            fontWeight = FontWeight.Bold,
            fontSize = if (last == null) 22.sp else 44.sp,
        )
        tally.lastValue?.let { v ->
            Text("${Units.reading(v, unit, 5)}   ${"%+.2f".format(tally.lastDeviation ?: 0.0)} %", color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 15.sp)
        }
        Text("Good ${tally.pass}   Low ${tally.low}   High ${tally.high}", color = Palette.textDim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
    }
    if (tally.values.size >= 5) {
        TrendHistogram(tally.values, unit, Modifier.fillMaxWidth().height(LocalScreen.current.chart(110.dp)))
        val fit = androidx.compose.runtime.remember(tally.values, sort) { org.openosc.core.dmm.Capability.of(tally.values, sort.low, sort.high) }
        fit?.let {
            Text(
                "Mean ${Units.reading(it.mean, unit, 5)}   σ ${Units.reading(it.stdDev, unit, 3)}   Cp ${"%.2f".format(it.cp)}   Cpk ${"%.2f".format(it.cpk)}   ${it.verdict}",
                color = if (it.cpk >= 1.33) Palette.ok else if (it.cpk >= 1.0) Palette.warn else Palette.bad,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
            )
        }
    }
    FlowRow {
        ActionButton("Stop sorting", Palette.bad) { vm.assistant.update { it.copy(sort = null) } }
        ActionButton("Reset count") { vm.assistant.resetTally() }
    }
}

/** Battery capacity: integrates the current until the cut-off voltage. */
@Composable
fun BatterySection(vm: AppViewModel, fn: MeterFunction?) {
    val st by vm.assistant.dischargeState.collectAsState()
    var loadText by rememberSaveable { mutableStateOf("") }
    var cutoffText by rememberSaveable { mutableStateOf("") }
    var nominalText by rememberSaveable { mutableStateOf("") }

    SectionTitle("Battery capacity test")
    val s = st
    if (s == null) {
        Text(
            "Either measure the battery voltage (V DC) with a known load resistor across it, or the current (A DC) in series with any load. " +
                "The phone integrates mAh and Wh and stops at the cut-off voltage (V DC). Keeps running on the other tabs.",
            color = Palette.textDim,
            fontSize = 12.sp,
        )
        Row {
            OutlinedTextField(value = loadText, onValueChange = { loadText = it }, label = { Text("Load, Ω") }, singleLine = true, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(value = cutoffText, onValueChange = { cutoffText = it }, label = { Text("Cut-off, V") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        OutlinedTextField(value = nominalText, onValueChange = { nominalText = it }, label = { Text("Battery voltage for Wh (A DC mode)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        val load = Units.parse(loadText)
        val ready = (fn == MeterFunction.VDC && load != null && load > 0) || fn == MeterFunction.ADC
        ActionButton("Start test", if (ready) Palette.ok else Palette.textDim) {
            if (ready) {
                vm.assistant.startDischarge(load, Units.parse(cutoffText), Units.parse(nominalText))
                vm.meterNeeded(true)
            }
        }
        if (!ready) Text("Select V DC (and enter the load) or A DC first.", color = Palette.warn, fontSize = 12.sp)
        return
    }
    val h = (s.elapsedS / 3600).toInt()
    val mnt = ((s.elapsedS % 3600) / 60).toInt()
    val sec = (s.elapsedS % 60).toInt()
    Column(Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(14.dp)).padding(14.dp)) {
        Text(
            if (s.done) "Finished at the cut-off" else if (vm.assistant.dischargeRunning) "Running" else "Stopped",
            color = if (s.done) Palette.ok else Palette.warn,
            fontWeight = FontWeight.SemiBold,
        )
        Text("%.0f mAh".format(s.mAh), color = Palette.ok, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 40.sp)
        Text(
            listOfNotNull(
                "%.2f Wh".format(s.mWh / 1000).takeIf { s.mWh > 0 },
                "%d:%02d:%02d".format(h, mnt, sec),
                s.volts?.let { Units.format(it, "V", 4) },
                s.amps?.let { Units.format(it, "A", 3) },
                s.startVolts?.let { "start ${Units.format(it, "V", 4)}" },
            ).joinToString("   "),
            color = Palette.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
        )
    }
    FlowRow {
        if (vm.assistant.dischargeRunning) ActionButton("Stop", Palette.bad) { vm.assistant.stopDischarge() }
        ActionButton("Clear") { vm.assistant.clearDischarge() }
    }
}
