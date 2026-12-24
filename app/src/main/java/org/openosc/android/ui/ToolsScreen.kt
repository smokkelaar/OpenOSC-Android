@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openosc.android.AppViewModel
import org.openosc.android.Connection
import org.openosc.core.analysis.CsvIo
import org.openosc.core.device.Screenshot
import org.openosc.core.device.SettingsBackup
import org.openosc.core.files.FileStore
import org.openosc.core.files.RemoteFile
import java.io.ByteArrayOutputStream
import java.time.OffsetDateTime

@Composable
fun ToolsScreen(vm: AppViewModel) {
    AdaptivePanes(
        listOf(
            {
                ScreenHeader("Tools", vm)
                DeviceCard(vm)
                TestProcedureCard(vm)
                LiveShareCard(vm)
                HelpCard()
            },
            {
                ScreenshotCard(vm)
                FilesCard(vm)
                BackupCard(vm)
            },
            {
                ExportCard(vm)
                ConsoleCard(vm)
            },
        ),
        spacing = 10.dp,
        modifier = Modifier.background(Palette.background),
    )
}

@Composable
private fun DeviceCard(vm: AppViewModel) {
    val engine by vm.engine.collectAsState()
    val info = collectOrNull(engine?.info)
    val connection by vm.connection.collectAsState()
    Card("Instrument") {
        val c = connection
        if (c is Connection.Connected) Text("Link: ${c.description}", color = Palette.text, fontSize = 13.sp)
        info?.let { i ->
            Mono("Model    ${i.model.ifEmpty { "?" }}")
            Mono("Firmware ${i.firmware.ifEmpty { "?" }}")
            Mono("Channels ${i.channels}   record ${i.maxRecord ?: "?"} pts")
            Mono("Data     ${i.dataKinds.sorted().joinToString(" ")}")
            if (i.calibrations.isNotEmpty()) Mono("Cal      ${i.calibrations.sorted().joinToString(" ")}")
            Mono("Parallel ${if (i.parallel) "yes (scope + DMM + generator together)" else "no"}")
            Text(i.idn, color = Palette.textDim, fontSize = 11.sp)
        }
        ActionButton("Disconnect", Palette.bad) { vm.disconnect() }
    }
}

@Composable
private fun ScreenshotCard(vm: AppViewModel) {
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val savePng = rememberSaveFile("image/png") { note = it }
    Card("Meter screenshot") {
        Text("Grabs the instrument's live screen (320×240) over the link.", color = Palette.textDim, fontSize = 12.sp)
        FlowRow {
            ActionButton(if (busy) "Capturing…" else "Capture") {
                val s = vm.session.value ?: return@ActionButton
                if (busy) return@ActionButton
                busy = true
                vm.viewModelScope.launch {
                    val bytes = Screenshot.capture(s)
                    val bmp = bytes?.let { withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(it, 0, it.size) } }
                    bitmap = bmp
                    note = if (bmp == null) "No screenshot: DISP:DATA? gave no image" else null
                    busy = false
                }
            }
            bitmap?.let { b ->
                ActionButton("Save PNG") {
                    val out = ByteArrayOutputStream()
                    b.compress(Bitmap.CompressFormat.PNG, 100, out)
                    savePng("openosc-screen-${stamp()}.png", out.toByteArray())
                }
                val context = androidx.compose.ui.platform.LocalContext.current
                ActionButton("Share") {
                    val out = ByteArrayOutputStream()
                    b.compress(Bitmap.CompressFormat.PNG, 100, out)
                    note = shareBytes(context, "openosc-screen-${stamp()}.png", "image/png", out.toByteArray())?.let { "Share failed: $it" }
                }
            }
        }
        bitmap?.let { b ->
            Image(
                b.asImageBitmap(),
                contentDescription = "Meter screen",
                filterQuality = FilterQuality.None,
                modifier = Modifier.fillMaxWidth().aspectRatio(b.width.toFloat() / b.height),
            )
        }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }
    }
}

@Composable
private fun FilesCard(vm: AppViewModel) {
    val store by vm.files.collectAsState()
    var folder by remember { mutableStateOf(FileStore.FOLDERS.first()) }
    var files by remember { mutableStateOf<List<RemoteFile>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<Pair<RemoteFile, Any>?>(null) }
    var confirmDelete by remember { mutableStateOf<RemoteFile?>(null) }
    val save = rememberSaveFile("application/octet-stream") { note = it }
    val saveCsv = rememberSaveFile("text/csv") { note = it }
    val savePng = rememberSaveFile("image/png") { note = it }

    fun refresh() {
        val s = store ?: return
        busy = true
        vm.viewModelScope.launch {
            files = try {
                s.list(folder)
            } catch (e: Exception) {
                note = e.message
                emptyList()
            }
            busy = false
        }
    }

    LaunchedEffect(store, folder) {
        files = null
        preview = null
        refresh()
    }

    fun download(f: RemoteFile, then: (ByteArray) -> Unit) {
        val s = store ?: return
        busy = true
        note = "Downloading ${f.name}…"
        vm.viewModelScope.launch {
            val bytes = try {
                s.download(f)
            } catch (e: Exception) {
                note = e.message
                null
            }
            busy = false
            if (bytes == null) {
                note = "Download of ${f.name} failed"
            } else {
                note = null
                then(bytes)
            }
        }
    }

    Card("Files on the meter") {
        FlowRow {
            for (f in FileStore.FOLDERS) Choice(f.lowercase().replaceFirstChar { it.uppercase() }, f == folder) { folder = f }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val list = files
        when {
            list == null -> Unit
            list.isEmpty() -> Text("No files in $folder.", color = Palette.textDim, fontSize = 13.sp)
            else -> for (f in list.take(60)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                        Text(sizeText(f.size), color = Palette.textDim, fontSize = 11.sp)
                    }
                    TextButton(onClick = {
                        download(f) { bytes ->
                            preview = when {
                                f.mime.startsWith("image/") -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { f to it }
                                else -> f to String(bytes, Charsets.UTF_8)
                            }
                        }
                    }) { Text("View") }
                    TextButton(onClick = {
                        download(f) { bytes ->
                            when (f.mime) {
                                "text/csv" -> saveCsv(f.plainName, bytes)
                                "image/png" -> savePng(f.plainName, bytes)
                                else -> save(f.plainName, bytes)
                            }
                        }
                    }) { Text("Save") }
                    TextButton(onClick = { confirmDelete = f }) { Text("Delete", color = Palette.bad) }
                }
            }
        }
        preview?.let { (f, content) ->
            SectionTitle(f.plainName)
            when (content) {
                is Bitmap -> Image(content.asImageBitmap(), f.name, filterQuality = FilterQuality.None, modifier = Modifier.fillMaxWidth().aspectRatio(content.width.toFloat() / content.height))
                is String -> {
                    Text(
                        content.lineSequence().take(25).joinToString("\n"),
                        color = Palette.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.fillMaxWidth().background(Palette.surfaceHigh, RoundedCornerShape(8.dp)).padding(8.dp),
                    )
                    if (f.mime == "text/csv") {
                        ActionButton("Show on the scope as REF") {
                            val n = vm.loadReference(CsvIo.parseCapture(content))
                            note = if (n > 0) "Loaded $n reference trace(s); see the Scope tab" else "No waveform columns found in this file"
                        }
                    }
                }
            }
            TextButton(onClick = { preview = null }) { Text("Close preview") }
        }
        FlowRow { ActionButton("Refresh") { refresh() } }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }
    }

    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${f.name}?") },
            text = { Text("The file is removed from the meter for good.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    val s = store ?: return@TextButton
                    vm.viewModelScope.launch {
                        val err = s.delete(f)
                        note = err?.let { "Not deleted: $it" } ?: "Deleted ${f.name}"
                        refresh()
                    }
                }) { Text("Delete", color = Palette.bad) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun BackupCard(vm: AppViewModel) {
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<Map<String, String>?>(null) }
    var failures by remember { mutableStateOf<List<String>>(emptyList()) }
    val saveJson = rememberSaveFile("application/json") { note = it }
    val open = rememberOpenFile { bytes, err ->
        if (bytes == null) {
            note = "Could not read the file: $err"
        } else {
            try {
                pendingRestore = SettingsBackup.fromJson(String(bytes, Charsets.UTF_8))
            } catch (e: Exception) {
                note = "Not a settings backup: ${e.message}"
            }
        }
    }
    Card("Settings backup") {
        Text(
            "Saves every setting the firmware exposes (display, trigger and scope shortcuts, generator, DMM options…) to a file on the phone, and puts it back later or on another meter.",
            color = Palette.textDim,
            fontSize = 12.sp,
        )
        progress?.let { (i, n) ->
            LinearProgressIndicator(progress = { if (n > 0) i.toFloat() / n else 0f }, modifier = Modifier.fillMaxWidth())
            Text("$i of $n", color = Palette.textDim, fontSize = 12.sp)
        }
        FlowRow {
            ActionButton("Back up") {
                val s = vm.session.value ?: return@ActionButton
                if (progress != null) return@ActionButton
                progress = 0 to 0
                vm.viewModelScope.launch {
                    val values = SettingsBackup.read(s) { i, n -> progress = i to n }
                    progress = null
                    if (values.isEmpty()) {
                        note = "The meter listed no settings (SYST:SET:KEYS?)"
                    } else {
                        val idn = vm.engine.value?.info?.value?.idn ?: ""
                        note = "${values.size} settings read"
                        saveJson("openosc-settings-${stamp()}.json", SettingsBackup.toJson(values, idn, OffsetDateTime.now().toString()).toByteArray())
                    }
                }
            }
            ActionButton("Restore…") { open(arrayOf("application/json", "text/plain", "application/octet-stream")) }
        }
        if (failures.isNotEmpty()) {
            Text("Not applied:", color = Palette.warn, fontSize = 12.sp)
            for (f in failures.take(20)) Text(f, color = Palette.textDim, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }
    }
    pendingRestore?.let { values ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Restore ${values.size} settings?") },
            text = { Text("The meter's current settings are overwritten by the ones in this file.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingRestore = null
                    val s = vm.session.value ?: return@TextButton
                    progress = 0 to values.size
                    vm.viewModelScope.launch {
                        failures = SettingsBackup.write(s, values) { i, n -> progress = i to n }
                        progress = null
                        note = "Restored ${values.size - failures.size} of ${values.size} settings"
                    }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ExportCard(vm: AppViewModel) {
    val processed by vm.processed.collectAsState()
    val reference by vm.reference.collectAsState()
    var note by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { note = it }
    val open = rememberOpenFile { bytes, err ->
        note = if (bytes == null) {
            "Could not read the file: $err"
        } else {
            val n = vm.loadReference(CsvIo.parseCapture(String(bytes, Charsets.UTF_8)))
            if (n > 0) "Loaded $n reference trace(s); see the Scope tab" else "No waveform columns found in this file"
        }
    }
    Card("Waveform files") {
        Text("Save the frame on screen (after averaging and math) as CSV, or load a CSV as reference traces.", color = Palette.textDim, fontSize = 12.sp)
        FlowRow {
            val p = processed
            ActionButton("Save frame CSV") {
                if (p != null) saveCsv("openosc-frame-${stamp()}.csv", CsvIo.frameToCsv(p.traces).toByteArray())
            }
            ActionButton("Load CSV as REF…") { open(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/octet-stream")) }
            if (reference.isNotEmpty()) ActionButton("Clear REF", Palette.bad) { vm.clearReference() }
        }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }
    }
}

@Composable
private fun ConsoleCard(vm: AppViewModel) {
    val log by vm.log.collectAsState()
    val session by vm.session.collectAsState()
    var cmd by remember { mutableStateOf("") }
    var trace by remember(session) { mutableStateOf(session?.traceTraffic ?: false) }
    var history by remember { mutableStateOf<List<String>>(emptyList()) }

    fun send() {
        val s = session ?: return
        val c = cmd.trim()
        if (c.isEmpty()) return
        cmd = ""
        history = (history + "> $c").takeLast(200)
        vm.viewModelScope.launch {
            val out = if (c.contains('?')) {
                s.query(c, 3000) ?: "(no reply)"
            } else {
                val errs = s.commandResult(c)
                if (errs.isEmpty()) "OK" else errs.joinToString("; ")
            }
            history = (history + out.take(2000)).takeLast(200)
        }
    }

    Card("SCPI console") {
        Text("Talk to the firmware directly. Queries (with ?) show the reply, commands show the error queue.", color = Palette.textDim, fontSize = 12.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = cmd,
                onValueChange = { cmd = it },
                singleLine = true,
                label = { Text("Command, e.g. *IDN?") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            ActionButton("Send") { send() }
        }
        FlowRow {
            for (q in listOf("*IDN?", "SYST:CAP?", "SYST:ERR?", "ACQ:STAT?", "DMM:MEAS?")) Choice(q, false) { cmd = q }
        }
        if (history.isNotEmpty()) {
            Text(
                history.takeLast(30).joinToString("\n"),
                color = Palette.text,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.fillMaxWidth().background(Palette.surfaceHigh, RoundedCornerShape(8.dp)).padding(8.dp),
            )
        }
        SwitchRow("Trace all traffic in the log below", trace) {
            trace = it
            session?.traceTraffic = it
        }
        SectionTitle("Log")
        val context = LocalContext.current
        var shareNote by remember { mutableStateOf<String?>(null) }
        FlowRow {
            ActionButton("Share log") { shareNote = shareBytes(context, "openosc-log-${stamp()}.txt", "text/plain", vm.logReport().toByteArray()) }
        }
        shareNote?.let { Text(it, color = Palette.warn, fontSize = 12.sp) }
        Text(
            log.takeLast(40).joinToString("\n").ifEmpty { "(empty)" },
            color = Palette.textDim,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            modifier = Modifier.fillMaxWidth().background(Palette.surfaceHigh, RoundedCornerShape(8.dp)).padding(8.dp),
        )
    }
}

@Composable
private fun Mono(text: String) {
    Text(text, color = Palette.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Normal)
}

private fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
    bytes >= 1_000 -> "%.1f kB".format(bytes / 1e3)
    else -> "$bytes B"
}

@Composable
private fun HelpCard() {
    var open by remember { mutableStateOf(false) }
    Card("How to use the scope") {
        if (!open) {
            TextButton(onClick = { open = true }) { Text("Show gestures and tips") }
        } else {
            for (line in listOf(
                "Pinch horizontally: change the timebase (running) or zoom into the record (stopped).",
                "Drag sideways: move the trigger point (running) or pan through the record (stopped).",
                "Drag up or down along the left edge: move the selected channel; along the right edge: the trigger level.",
                "Double-tap: trigger point back to the middle, or leave the zoom when stopped.",
                "Mouse: the wheel changes the timebase or the zoom, with Shift the V/div. Keyboard: Space runs or stops, S single, A auto, + and − the timebase, 1 and 2 pick a channel, Page Up and Page Down its V/div, Ctrl+1 to Ctrl+5 the tabs.",
                "Cursors: turn them on under Cursors, then drag the lines.",
                "STOP fetches the whole record; the strip above the plot shows where you are in it.",
                "History & mask: slide back through the last 100 frames, or let every frame be checked against REF.",
                "Turn the phone on its side for a wide plot; on a tablet the channel and trigger controls stay beside it.",
            )) {
                Text("• $line", color = Palette.text, fontSize = 13.sp)
            }
            TextButton(onClick = { open = false }) { Text("Hide") }
        }
    }
}
