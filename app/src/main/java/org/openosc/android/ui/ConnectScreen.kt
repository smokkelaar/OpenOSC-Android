@file:OptIn(ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.BuildConfig
import org.openosc.android.Connection
import org.openosc.android.transport.BleTransport
import org.openosc.core.dsp.Analysis

@Composable
fun ConnectScreen(vm: AppViewModel) {
    val connection by vm.connection.collectAsState()
    val lastHost by vm.lastHost.collectAsState()
    var host by remember(lastHost) { mutableStateOf(lastHost) }
    val busy = connection is Connection.Connecting
    val safe by vm.safeConnect.collectAsState()
    val context = LocalContext.current
    var shareNote by remember { mutableStateOf<String?>(null) }
    fun shareLog() {
        shareNote = shareBytes(context, "openosc-log-${stamp()}.txt", "text/plain", vm.logReport().toByteArray())
    }

    val cablePane: @Composable () -> Unit = {
        Text("OpenOSC", style = MaterialTheme.typography.headlineMedium, color = Palette.text, fontWeight = FontWeight.Bold)
        Text(
            "Scope, multimeter and generator of a ZT703S or ZT706S running OpenOSC firmware, with the phone doing the heavy lifting.",
            color = Palette.textDim,
            fontSize = 14.sp,
        )
        // No meter at hand: the demo is one tap away instead of at the bottom of the page.
        if (connection !is Connection.Connecting) {
            androidx.compose.material3.TextButton(onClick = { vm.connectDemo() }) { Text("No meter here? Try the demo") }
        }

        when (val c = connection) {
            is Connection.Connecting -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Connecting: ${c.what}…", color = Palette.text)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { vm.disconnect() }) { Text("Cancel") }
            }
            is Connection.Failed -> Column(
                Modifier.fillMaxWidth().background(Palette.bad.copy(alpha = 0.15f), RoundedCornerShape(10.dp)).padding(12.dp),
            ) {
                Text("Connection failed", color = Palette.bad, fontWeight = FontWeight.SemiBold)
                Text(c.message, color = Palette.text, fontSize = 13.sp)
                FlowRow {
                    if (vm.canRetry) TextButton(onClick = { vm.retry() }) { Text("Try again") }
                    if (!safe) {
                        TextButton(onClick = {
                            vm.setSafeConnect(true)
                            if (vm.canRetry) vm.retry()
                        }) { Text("Try a safe connection") }
                    }
                    TextButton(onClick = { shareLog() }) { Text("Share log") }
                    TextButton(onClick = { vm.clearFailure() }) { Text("Dismiss") }
                }
                shareNote?.let { Text(it, color = Palette.warn, fontSize = 12.sp) }
            }
            else -> Unit
        }

        Card("USB-C cable") {
            Text(
                "Connect the meter with a USB-C cable (OTG). Android asks once for permission; with the OpenOSC firmware the app also opens by itself when you plug in.",
                color = Palette.textDim,
                fontSize = 13.sp,
            )
            Button(onClick = { vm.connectUsb() }, enabled = !busy) { Text("Connect over USB") }
            SwitchRow("Safe connection (minimal traffic)", safe) { vm.setSafeConnect(it) }
            Text(
                "For a meter that drops the link or restarts while connected: small frames about 4 times a second, no multimeter next to the scope, no overview strip. Applies to USB, Wi-Fi and Bluetooth.",
                color = Palette.textDim,
                fontSize = 12.sp,
            )
        }

    }

    val wirelessPane: @Composable () -> Unit = {
        Card("Wi-Fi (wireless module)") {
            Text(
                "Join the meter's access point, or the same network, and connect to its SCPI port 5025. A PC running the firmware emulator works the same way (address:port).",
                color = Palette.textDim,
                fontSize = 13.sp,
            )
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("Address") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { if (!busy && host.isNotBlank()) vm.connectWifi(host) }),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow {
                for (h in listOf("192.168.4.1", "openosc.local")) Choice(h, host == h) { host = h }
            }
            Button(onClick = { vm.connectWifi(host) }, enabled = !busy && host.isNotBlank()) { Text("Connect over Wi-Fi") }
        }

        BluetoothCard(vm, busy)

        Card("No meter at hand?") {
            Text(
                "The demo is a simulated ZT703S: a 1 kHz sine on CH1, a 5 kHz pulse on CH2, a multimeter, a generator, a Bode analyser with a 1 kHz low-pass filter and some files.",
                color = Palette.textDim,
                fontSize = 13.sp,
            )
            OutlinedButton(onClick = { vm.connectDemo() }, enabled = !busy) { Text("Start the demo") }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "Version ${BuildConfig.VERSION_NAME} · native DSP ${if (Analysis.available) "active" else "not loaded"}",
            color = Palette.textDim,
            fontSize = 12.sp,
        )
    }

    Box(Modifier.fillMaxSize().background(Palette.background).safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        AdaptivePanes(
            listOf(cablePane, wirelessPane),
            LocalScreen.current.columns.coerceAtMost(2),
            spacing = 14.dp,
            modifier = Modifier.widthIn(max = 1100.dp).padding(horizontal = 8.dp),
        )
    }
}

@Composable
fun Card(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(12.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, color = Palette.text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        content()
    }
}

@Composable
private fun BluetoothCard(vm: AppViewModel, busy: Boolean) {
    val devices by vm.bleDevices.collectAsState()
    val scanning by vm.bleScanning.collectAsState()
    val error by vm.bleError.collectAsState()
    var denied by remember { mutableStateOf(false) }
    val last = remember { vm.lastBle() }
    val askThenScan = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        denied = result.values.any { !it }
        if (!denied) vm.scanBle()
    }
    val askThenConnect = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        denied = result.values.any { !it }
        if (!denied && last != null) vm.connectBle(last)
    }
    Card("Bluetooth (wireless module)") {
        Text(
            "No cable and no Wi-Fi network: turn on Bluetooth LE in the meter's wireless menu. The first time, Android asks for the BLE PIN shown on the meter. Slower than USB, so the app fetches fewer points.",
            color = Palette.textDim,
            fontSize = 13.sp,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { askThenScan.launch(BleTransport.permissions()) }, enabled = !busy && !scanning) { Text(if (scanning) "Searching…" else "Search") }
            if (scanning) {
                Spacer(Modifier.width(10.dp))
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
            if (last != null && devices.isEmpty() && !scanning) {
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { askThenConnect.launch(BleTransport.permissions()) }, enabled = !busy) { Text("Reconnect ${last.name}") }
            }
        }
        for (d in devices) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(d.name, color = Palette.text, fontSize = 14.sp)
                    Text("${d.address} · ${d.rssi} dBm", color = Palette.textDim, fontSize = 11.sp)
                }
                TextButton(onClick = { vm.connectBle(d) }, enabled = !busy) { Text("Connect") }
            }
        }
        if (denied) Text("Bluetooth permission was not given. Allow \"Nearby devices\" for OpenOSC in Android's settings.", color = Palette.warn, fontSize = 12.sp)
        error?.let { Text(it, color = Palette.warn, fontSize = 12.sp) }
    }
}
