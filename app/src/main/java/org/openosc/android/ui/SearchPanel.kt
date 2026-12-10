package org.openosc.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.analysis.EventSearch
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.scope.Units

/** Rows listed under the search; the arrows step through all matches. */
private const val LISTED = 40

/**
 * Search and navigate: finds every edge, pulse, runt or gap in the record that meets a width
 * condition, with the width statistics, and moves the zoomed view from one match to the next.
 */
@Composable
internal fun SearchPanel(vm: AppViewModel, p: ProcessedFrame?, stopped: Boolean, window: Pair<Double, Double>, onClose: () -> Unit) {
    var kind by rememberSaveable { mutableStateOf(EventSearch.Kind.POSITIVE) }
    var channel by rememberSaveable { mutableIntStateOf(1) }
    var condition by rememberSaveable { mutableStateOf(EventSearch.Condition.ANY) }
    var limitText by rememberSaveable { mutableStateOf("") }
    var levelText by rememberSaveable { mutableStateOf("") }
    var current by remember { mutableIntStateOf(-1) }
    var saveNote by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { saveNote = it }
    DisposableEffect(Unit) { onDispose { vm.searchMarks.value = emptyList<Pair<Double, Double?>>() to -1 } }
    Panel("Search the record", onClose) {
        ChoiceRow(null, EventSearch.Kind.entries.toList(), kind, { it.label }) {
            kind = it
            current = -1
        }
        ChoiceRow("Channel", listOf(1, 2), channel, { chName(it) }, Palette.channel(channel)) {
            channel = it
            current = -1
        }
        val widthName = if (kind == EventSearch.Kind.RISING || kind == EventSearch.Kind.FALLING) "Period" else "Width"
        ChoiceRow(widthName, EventSearch.Condition.entries.toList(), condition, { it.label }) {
            condition = it
            current = -1
        }
        Row {
            if (condition != EventSearch.Condition.ANY) {
                OutlinedTextField(
                    value = limitText,
                    onValueChange = { limitText = it },
                    label = { Text("Limit, e.g. 15u or 2m") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
            }
            OutlinedTextField(
                value = levelText,
                onValueChange = { levelText = it },
                label = { Text(if (kind == EventSearch.Kind.RUNT) "Low, high in V (empty: 25, 75 %)" else "Level in V (empty: the middle)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
        }
        val t = p?.traces?.get(channel)
        val limit = Units.parse(limitText)
        val result = remember(p, kind, channel, condition, limit, levelText) {
            val parts = levelText.split(',').mapNotNull { Units.parse(it.trim()) }
            t?.let {
                EventSearch.search(
                    it.samples(), it.t0, it.dt, kind,
                    level = if (kind != EventSearch.Kind.RUNT) parts.firstOrNull() else null,
                    low = if (kind == EventSearch.Kind.RUNT) parts.getOrNull(0) else null,
                    high = if (kind == EventSearch.Kind.RUNT) parts.getOrNull(1) else null,
                    condition = if (limit == null) EventSearch.Condition.ANY else condition,
                    limit = limit,
                )
            }
        }
        if (result == null) {
            LaunchedEffect(Unit) { vm.searchMarks.value = emptyList<Pair<Double, Double?>>() to -1 }
            Text("No trace on ${chName(channel)}.", color = Palette.textDim, fontSize = 12.sp)
            return@Panel
        }
        val events = result.events
        LaunchedEffect(result, current) { vm.searchMarks.value = events.map { it.t to it.width } to current }
        val levels = if (kind == EventSearch.Kind.RUNT) {
            "between ${Units.format(result.low, "V", 3)} and ${Units.format(result.high, "V", 3)}"
        } else {
            "at ${Units.format(result.level, "V", 3)}"
        }
        Text(
            "${result.total} found $levels" + if (result.total > events.size) " (the first ${events.size} kept)" else "",
            color = Palette.text,
            fontSize = 14.sp,
            modifier = Modifier.testTag("search-count"),
        )
        val widths = result.widths
        if (widths.isNotEmpty()) {
            val mean = widths.average()
            Text(
                "$widthName  min ${Units.format(widths.min(), "s", 3)}  mean ${Units.format(mean, "s", 3)}  max ${Units.format(widths.max(), "s", 3)}",
                color = Palette.textDim,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (!stopped) {
            Text("This frame only. Stop or Single to search the whole record and jump to each match.", color = Palette.textDim, fontSize = 12.sp)
        }
        if (events.isEmpty()) return@Panel

        fun go(i: Int) {
            current = i.coerceIn(0, events.size - 1)
            if (!stopped) return
            val e = events[current]
            val span = window.second - window.first
            val w = e.width ?: 0.0
            val newSpan = if (w > 0.6 * span) 2 * w else span
            val centre = e.t + w / 2
            vm.localWindow.value = (centre - newSpan / 2) to (centre + newSpan / 2)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("CSV") {
                val head = "n,time_s,${widthName.lowercase()}_s,peak_v\n"
                val body = events.withIndex().joinToString("\n") { (i, e) -> "${i + 1},${e.t},${e.width ?: ""},${e.peak ?: ""}" }
                saveCsv("openosc-search-${stamp()}.csv", (head + body + "\n").toByteArray())
            }
            Spacer(Modifier.width(6.dp))
            SmallButton("◀") { go(if (current < 0) events.size - 1 else current - 1) }
            Spacer(Modifier.width(6.dp))
            SmallButton("▶") { go(current + 1) }
            Spacer(Modifier.width(10.dp))
            Text(if (current < 0) "tap a match to go there" else "${current + 1} of ${events.size}", color = Palette.textDim, fontSize = 12.sp)
        }
        saveNote?.let { Text(it, color = Palette.textDim, fontSize = 11.sp) }
        Column {
            for (i in 0 until minOf(events.size, LISTED)) {
                val e = events[i]
                Text(
                    "%3d  %s".format(i + 1, Units.format(e.t, "s", 4)) +
                        (e.width?.let { "   ${widthName.lowercase()} ${Units.format(it, "s", 3)}" } ?: "") +
                        (e.peak?.let { "   peak ${Units.format(it, "V", 3)}" } ?: ""),
                    color = if (i == current) Palette.accent else Palette.text,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (i == current) Palette.background else Palette.surface)
                        .clickable { go(i) }
                        .padding(vertical = 3.dp),
                )
            }
            if (events.size > LISTED) Text("… ${events.size - LISTED} more: use the arrows.", color = Palette.textDim, fontSize = 12.sp)
        }
    }
}
