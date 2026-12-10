@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.core.scope.Units
import org.openosc.core.share.LiveAccess
import org.openosc.core.share.LiveServer
import org.openosc.core.testplan.StepKind
import org.openosc.core.testplan.TestPlanText

/**
 * A guided test procedure: a list of test points with limits, written as plain text. The
 * phone prompts each step aloud, switches the meter to the right function, locks in the
 * reading once it settles, judges it and moves on, so both hands stay on the probes.
 */
@Composable
fun TestProcedureCard(vm: AppViewModel) {
    val text by vm.testPlanText.collectAsState()
    val view by vm.testRun.collectAsState()
    val meter by vm.meter.collectAsState()
    val reading = collectOrNull(meter?.reading)
    val processed by vm.processed.collectAsState()
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }
    var editing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val saveCsv = rememberSaveFile("text/csv") { note = it }
    val context = LocalContext.current

    Card("Test procedure") {
        val v = view
        if (v == null) {
            val parsed = remember(text) { TestPlanText.parse(text) }
            Text(
                "Write the test points with their limits, one per line, then start: the phone reads each step aloud, switches the meter, " +
                    "locks in the reading once it is steady and says pass or fail. Volume keys: up = yes or skip, down = no or back.",
                color = Palette.textDim,
                fontSize = 12.sp,
            )
            Text("${parsed.plan.name}: ${parsed.plan.steps.size} steps", color = Palette.text, fontSize = 14.sp)
            if (editing) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { vm.setTestPlanText(it) },
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                )
                Text(
                    "METER <VDC|VAC|ADC|AAC|OHM|CONT|DIODE|CAP|TEMP> <min> <max> | name\nSCOPE CH1 <FREQ|VPP|RMS|DUTY|RISE|…> <min> <max> | name\n" +
                        "CHECK | question      (- leaves a limit open; 4k7, 100m and 8M work)",
                    color = Palette.textDim,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            } else {
                for ((i, s) in parsed.plan.steps.withIndex().take(8)) {
                    Text("${i + 1}. ${s.name}  ·  ${s.source()}  ${s.limits()}", color = Palette.textDim, fontSize = 12.sp, maxLines = 1)
                }
                if (parsed.plan.steps.size > 8) Text("… ${parsed.plan.steps.size - 8} more", color = Palette.textDim, fontSize = 12.sp)
            }
            for (e in (errors + parsed.errors).distinct()) Text(e, color = Palette.warn, fontSize = 12.sp)
            FlowRow {
                ActionButton("Start", Palette.ok) { errors = vm.startTest() }
                ActionButton(if (editing) "Done editing" else "Edit plan") { editing = !editing }
                if (text != TestPlanText.EXAMPLE) ActionButton("Example") { vm.setTestPlanText(TestPlanText.EXAMPLE) }
            }
            return@Card
        }

        val run = v.run
        val total = run.plan.steps.size
        val step = run.current
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(run.plan.name, color = Palette.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Tag("${run.passed} pass", Palette.ok)
            androidx.compose.foundation.layout.Spacer(Modifier.width(6.dp))
            Tag("${run.failed} fail", if (run.failed > 0) Palette.bad else Palette.textDim)
        }
        LinearProgressIndicator(progress = { run.index.toFloat() / total }, modifier = Modifier.fillMaxWidth())

        if (step != null) {
            Column(
                Modifier.fillMaxWidth().background(Palette.surfaceHigh, RoundedCornerShape(12.dp)).padding(12.dp).testTag("test-step"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("Step ${run.index + 1} of $total", color = Palette.textDim, fontSize = 12.sp)
                Text(step.name, color = Palette.accent, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                Text("${step.source()}   ${step.limits()}", color = Palette.text, fontSize = 14.sp)
                val live: Pair<String, String>? = when (step.kind) {
                    StepKind.METER -> reading?.let { r ->
                        val wrongFunction = step.function != null && r.function != step.function
                        val value = if (r.overload) "OL" else Units.format(r.value, r.function?.unit ?: "", 5)
                        value to when {
                            wrongFunction -> "Switching the meter to ${step.function?.label}…"
                            run.waitingForMove -> "Move the probes to this test point"
                            r.overload || r.value == null -> "Put the probes on the test point"
                            else -> "Hold still: locks in when steady"
                        }
                    }
                    StepKind.SCOPE -> {
                        val m = step.measurement
                        val value = if (m != null) processed?.measurements?.get(step.channel)?.get(m) else null
                        Units.format(value, step.unit, 5) to when {
                            value == null -> "Waiting for a measurable signal on CH${step.channel}"
                            run.waitingForMove -> "Move the probe to this test point"
                            else -> "Locks in when steady"
                        }
                    }
                    StepKind.CHECK -> null
                }
                if (live != null) {
                    Text(live.first, color = Palette.text, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 34.sp)
                    Text(live.second, color = Palette.textDim, fontSize = 12.sp)
                }
            }
            FlowRow {
                if (step.kind == StepKind.CHECK) {
                    ActionButton("Yes", Palette.ok) { vm.testAnswer(true) }
                    ActionButton("No", Palette.bad) { vm.testAnswer(false) }
                } else {
                    ActionButton("Pass by hand", Palette.ok) { vm.testAnswer(true) }
                    ActionButton("Fail by hand", Palette.bad) { vm.testAnswer(false) }
                }
                ActionButton("Skip") { vm.testSkip() }
                if (run.index > 0) ActionButton("Back") { vm.testBack() }
                ActionButton("Stop", Palette.bad) { vm.stopTest() }
            }
        } else {
            Text(
                if (run.failed == 0) "All ${run.passed} steps passed" else "${run.failed} of $total steps failed",
                color = if (run.failed == 0) Palette.ok else Palette.bad,
                fontWeight = FontWeight.Bold,
                fontSize = 22.sp,
            )
            FlowRow {
                val name = "openosc-test-${stamp()}.csv"
                ActionButton("Export CSV") { saveCsv(name, run.csv().toByteArray()) }
                ActionButton("Share") { note = shareBytes(context, name, "text/csv", run.csv().toByteArray())?.let { "Share failed: $it" } }
                ActionButton("Run again", Palette.ok) { errors = vm.startTest() }
                ActionButton("Close") { vm.stopTest() }
            }
        }
        note?.let { Text(it, color = Palette.textDim, fontSize = 12.sp) }

        // The results so far, newest first.
        val results = run.results()
        for (i in results.indices.reversed()) {
            val r = results[i] ?: continue
            val s = run.plan.steps[i]
            val (tag, color) = when (r.pass) {
                true -> "PASS" to Palette.ok
                false -> "FAIL" to Palette.bad
                null -> "SKIP" to Palette.textDim
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 1.dp)) {
                Tag(tag, color)
                Text(
                    "  ${i + 1}. ${s.name}  " + (r.value?.let { Units.format(it, s.unit, 4) } ?: r.note),
                    color = Palette.text,
                    fontSize = 13.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * The live scope and meter in any browser on the same network (laptop, projector, a
 * colleague's phone), while the phone keeps the link to the meter.
 */
@Composable
fun LiveShareCard(vm: AppViewModel) {
    val urls by vm.liveUrls.collectAsState()
    val access by vm.liveAccess.collectAsState()
    val key by vm.liveKey.collectAsState()
    Card("Show on a computer") {
        Text(
            "Serves the live trace, measurements and meter reading as a web page on the local network. Open the address in a browser " +
                "on the same Wi-Fi or on the phone's hotspot. Read-only; the key in the address keeps strangers out.",
            color = Palette.textDim,
            fontSize = 12.sp,
        )
        SwitchRow("Share the live view", urls.isNotEmpty()) { vm.setLiveShare(it) }
        ChoiceRow("Password in the address", LiveAccess.entries.toList(), access, {
            when (it) {
                LiveAccess.RANDOM -> "New each time"
                LiveAccess.FIXED -> "My own"
                LiveAccess.OPEN -> "None"
            }
        }) { vm.setLiveAccess(it) }
        when (access) {
            LiveAccess.RANDOM -> Text(
                "A new random key every time sharing starts: reopen the new address after the app restarts.",
                color = Palette.textDim,
                fontSize = 12.sp,
            )
            LiveAccess.FIXED -> {
                var text by remember(key) { mutableStateOf(key) }
                val valid = LiveServer.validKey(text.trim())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it.take(32) },
                        label = { Text("Password (4 to 32 of a–z, 0–9, - _ .)") },
                        singleLine = true,
                        isError = !valid,
                        modifier = Modifier.weight(1f),
                    )
                    if (text.trim() != key) ActionButton("Save") { if (!vm.setLiveKey(text)) text = key }
                }
                Text(
                    "The address stays the same after the app restarts, so a bookmark or an open browser tab keeps working.",
                    color = Palette.textDim,
                    fontSize = 12.sp,
                )
            }
            LiveAccess.OPEN -> Text(
                "No password: anyone on this network can watch the live view (they cannot change anything). " +
                    "Use it only on a network you trust, such as the phone's own hotspot.",
                color = Palette.warn,
                fontSize = 12.sp,
            )
        }
        if (urls.isNotEmpty()) {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Column {
                    for (u in urls) Text(u, color = Palette.accent, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                }
            }
            val context = LocalContext.current
            ActionButton("Share the address") {
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, urls.first())
                }
                context.startActivity(android.content.Intent.createChooser(send, "OpenOSC live view"))
            }
        }
    }
}
