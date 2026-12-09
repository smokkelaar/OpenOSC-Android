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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.BuildConfig
import org.openosc.android.Connection
import org.openosc.core.dsp.Analysis

@Composable
fun ConnectScreen(vm: AppViewModel) {
    val connection by vm.connection.collectAsState()
    val lastHost by vm.lastHost.collectAsState()
    var host by remember(lastHost) { mutableStateOf(lastHost) }
    val busy = connection is Connection.Connecting

    Column(
        Modifier.fillMaxSize().background(Palette.background).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("OpenOSC", style = MaterialTheme.typography.headlineMedium, color = Palette.text, fontWeight = FontWeight.Bold)
        Text(
            "Scope, multimeter and generator of a ZT703S or ZT706S running OpenOSC firmware, with the phone doing the heavy lifting.",
            color = Palette.textDim,
            fontSize = 14.sp,
        )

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
                TextButton(onClick = { vm.clearFailure() }) { Text("Dismiss") }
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
        }

        Card("Wi-Fi (wireless module)") {
            Text(
                "Join the meter's access point, or the same network, and connect to its SCPI port 5025.",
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
