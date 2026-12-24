@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.ChannelSensor
import org.openosc.core.analysis.ChannelFilter
import org.openosc.core.dsp.MathOperation
import org.openosc.core.scope.Ladders
import org.openosc.core.scope.Units

private val clamps = listOf(
    "Volts" to null,
    "1 mV/A" to ChannelSensor(1000.0, "A"),
    "10 mV/A" to ChannelSensor(100.0, "A"),
    "100 mV/A" to ChannelSensor(10.0, "A"),
    "1 V/A" to ChannelSensor(1.0, "A"),
)

/** The channel on a current clamp, a shunt or another sensor: every level is shown in its unit. */
@Composable
internal fun SensorSettings(vm: AppViewModel, ch: Int, sensor: ChannelSensor?, color: Color) {
    fun set(s: ChannelSensor?) = vm.updateView { it.copy(sensors = if (s == null) it.sensors - ch else it.sensors + (ch to s)) }
    var custom by remember(ch) { mutableStateOf(sensor != null && clamps.none { it.second == sensor }) }
    SectionTitle("Shows")
    FlowRow {
        for ((name, s) in clamps) Choice(name, !custom && sensor == s, color) {
            custom = false
            set(s)
        }
        Choice("Other sensor", custom, color) {
            custom = true
            if (sensor == null) set(ChannelSensor(1.0, "A"))
        }
    }
    if (custom && sensor != null) key(ch) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("Per volt", sensor.perVolt, Modifier.weight(1f)) { v -> if (v != null && v != 0.0) set(sensor.copy(perVolt = v)) }
            var unit by remember { mutableStateOf(sensor.unit) }
            OutlinedTextField(
                value = unit,
                onValueChange = {
                    unit = it.take(6)
                    if (unit.isNotBlank()) set(sensor.copy(unit = unit.trim()))
                },
                label = { Text("Unit") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
        }
    }
    if (sensor != null) Text("The scale, measurements and cursors are in ${sensor.unit}. The trigger, the trend and exports stay in volts.", color = Palette.textDim, fontSize = 12.sp)
}

/** A filter on the channel itself, so the trace, its measurements and the decoder all see it. */
@Composable
internal fun ChannelFilterSettings(vm: AppViewModel, ch: Int, color: Color) {
    val processing by vm.processing.collectAsState()
    val f = processing.channelFilters[ch]
    fun set(n: ChannelFilter?) = vm.updateProcessing { it.copy(channelFilters = if (n == null) it.channelFilters - ch else it.channelFilters + (ch to n)) }
    val names = mapOf(null to "Off", MathOperation.LOWPASS to "Low-pass", MathOperation.HIGHPASS to "High-pass", MathOperation.NOTCH to "Notch")
    ChoiceRow("Filter (on the phone)", names.keys.toList(), f?.kind, { names[it] ?: "" }, color) { k ->
        set(
            when {
                k == null -> null
                // A notch starts on the mains; the others keep their corner.
                k == MathOperation.NOTCH -> ChannelFilter(k, 50.0)
                f == null || f.kind == MathOperation.NOTCH -> ChannelFilter(k, 1e3)
                else -> f.copy(kind = k)
            },
        )
    }
    if (f == null) return
    if (f.kind == MathOperation.NOTCH) {
        ChoiceRow(null, listOf(50.0, 60.0, 100.0, 120.0, 400.0), f.hz, { Units.format(it, "Hz", 2) }, color) { set(f.copy(hz = it)) }
    } else {
        Stepper("Corner", Units.format(f.hz, "Hz", 3), color, { set(f.copy(hz = Ladders.step(f.hz, -1, 1.0, 50e6))) }, { set(f.copy(hz = Ladders.step(f.hz, +1, 1.0, 50e6))) })
    }
    val shown by vm.processed.collectAsState()
    val dt = shown?.traces?.get(ch)?.dt
    if (dt != null && f.hz >= 0.45 / dt) Text("Above what this time base samples: the trace passes unchanged.", color = Palette.warn, fontSize = 12.sp)
}
