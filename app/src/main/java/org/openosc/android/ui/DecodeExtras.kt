@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.analysis.DecodeCsv
import org.openosc.core.analysis.DecoderConfig
import org.openosc.core.analysis.ProcessedFrame
import org.openosc.core.analysis.Protocol
import org.openosc.core.demo.ProtocolSignal
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind

/** The choice among the less common protocols, by where they are found. */
@Composable
internal fun ProtocolPicker(vm: AppViewModel, selected: Protocol?) {
    Column {
        for ((group, protocols) in Protocol.entries.groupBy { it.group }) {
            ChoiceRow(group, protocols, selected, { it?.label ?: "" }, Palette.ok) { p ->
                // The two lines go on CH1 and CH2 as the protocol names them.
                if (p != null && p != selected) vm.updateProcessing { it.copy(decoder = DecoderConfig.Custom(p)) }
            }
        }
    }
}

@Composable
internal fun ProtocolSettings(vm: AppViewModel, cfg: DecoderConfig.Custom, p: ProcessedFrame?, demo: Boolean) {
    val protocol = cfg.protocol
    fun set(c: DecoderConfig.Custom) = vm.updateProcessing { it.copy(decoder = c) }
    ChoiceRow(protocol.firstLine, listOf(1, 2), cfg.channel, { "CH$it" }, Palette.channel(cfg.channel)) { c -> set(cfg.copy(channel = c)) }
    protocol.secondLine?.let { Text("$it on CH${3 - cfg.channel}", color = Palette.textDim, fontSize = 13.sp) }
    if (protocol.rates.size > 1) {
        SwitchRow("Detect the bit rate" + (p?.decodedBaud?.let { " (${it.toInt()})" } ?: ""), cfg.baud == null) { on -> set(cfg.copy(baud = if (on) null else p?.decodedBaud ?: protocol.rates[0])) }
        if (cfg.baud != null) ChoiceRow("Bit rate", protocol.rates, cfg.baud, { it?.toInt().toString() }, Palette.ok) { set(cfg.copy(baud = it)) }
    }
    protocol.invertLabel?.let { SwitchRow(it, cfg.invert) { v -> set(cfg.copy(invert = v)) } }
    Text(protocol.hint, color = Palette.textDim, fontSize = 12.sp)
    if (demo) {
        ActionButton("Send one on the demo") {
            val e = vm.engine.value ?: return@ActionButton
            val s = ProtocolSignal.of(protocol)
            e.command("DEMO:SIG2 ${protocol.name}")
            if (s.twoLines) {
                // The logic levels of both lines, one above the other.
                e.setChannelScale(1, 2.0)
                e.setChannelOffset(1, 1.0)
            }
            e.setTriggerSource(2)
            e.setTriggerLevel(1.65)
            e.setTimeScale(s.timeScale)
            e.setTriggerPosition(10.0)
            set(cfg.copy(channel = if (s.twoLines) 1 else 2, invert = false, baud = null))
        }
    }
}

/** What was decoded: the note on what may be missing, the CAN database, the items and a table to keep. */
@Composable
internal fun DecodedItems(vm: AppViewModel, items: List<DecodedItem>, note: String?, can: Boolean) {
    var message by remember { mutableStateOf<String?>(null) }
    note?.let { Text(it, color = Palette.warn, fontSize = 13.sp) }
    if (can) {
        val dbc by vm.dbc.collectAsState()
        val open = rememberOpenFile { bytes, err -> message = if (bytes != null) vm.loadDbc(bytes) else err }
        FlowRow {
            ActionButton(if (dbc == null) "CAN database (.dbc)" else "Other .dbc") { open(arrayOf("*/*")) }
            if (dbc != null) ActionButton("Remove .dbc", Palette.bad) { vm.clearDbc() }
        }
        dbc?.let { d ->
            val lines = remember(items, d) { d.describe(items) }
            Text("${d.messages.size} messages in the database", color = Palette.textDim, fontSize = 12.sp)
            for (l in lines) Text(l, color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        }
    }
    if (items.isNotEmpty()) {
        SectionTitle("${items.size} items in this frame")
        val words = items.any { it.kind == DecodedKind.TEXT }
        val ascii = items.filter { it.kind == DecodedKind.DATA }.joinToString("") { d -> if (d.value in 32..126) d.value.toChar().toString() else "·" }
        if (ascii.isNotBlank() && !words) Text("Text: $ascii", color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        Text(items.joinToString(if (words) " · " else " ") { it.label(hex = true) }.take(1200), color = if (words) Palette.text else Palette.textDim, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        val save = rememberSaveFile("text/csv") { message = it }
        val context = LocalContext.current
        FlowRow {
            ActionButton("Export CSV") { save("openosc-decoded-${stamp()}.csv", DecodeCsv.toCsv(items).toByteArray()) }
            ActionButton("Share CSV") { message = shareBytes(context, "openosc-decoded-${stamp()}.csv", "text/csv", DecodeCsv.toCsv(items).toByteArray())?.let { "Share failed: $it" } }
        }
    }
    message?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }
}
