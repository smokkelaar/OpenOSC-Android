package org.openosc.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.openosc.android.AppViewModel
import org.openosc.android.Connection

enum class Tab(val label: String, val glyph: String) {
    SCOPE("Scope", "∿"), METER("Meter", "Ω"), GENERATOR("Generator", "≈"), BODE("Bode", "⟋"), TOOLS("Tools", "⚙")
}

@Composable
fun AppRoot(vm: AppViewModel) {
    val connection by vm.connection.collectAsState()
    val engine by vm.engine.collectAsState()
    var tab by rememberSaveable { mutableStateOf(Tab.SCOPE) }
    val connected = connection is Connection.Connected && engine != null
    val pip by vm.pip.collectAsState()

    if (pip) {
        PipView(vm)
        return
    }
    // The floating window follows the tab the user leaves from.
    LaunchedEffect(tab) {
        vm.activeTab.value = tab.name
        vm.pipContent.value = if (tab == Tab.METER) AppViewModel.PipContent.METER else AppViewModel.PipContent.SCOPE
    }
    if (!connected) {
        ConnectScreen(vm)
        return
    }
    BackHandler(enabled = tab != Tab.SCOPE) { tab = Tab.SCOPE }

    Scaffold(
        containerColor = Palette.background,
        bottomBar = {
            NavigationBar(containerColor = Palette.surface) {
                for (t in Tab.entries) {
                    NavigationBarItem(
                        selected = t == tab,
                        onClick = { tab = t },
                        modifier = Modifier.testTag("tab-${t.name}"),
                        icon = { Text(t.glyph, fontSize = 20.sp, fontWeight = FontWeight.Bold) },
                        label = { Text(t.label, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Palette.accent,
                            selectedTextColor = Palette.accent,
                            indicatorColor = Palette.accent.copy(alpha = 0.18f),
                            unselectedIconColor = Palette.textDim,
                            unselectedTextColor = Palette.textDim,
                        ),
                    )
                }
            }
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner)) {
            when (tab) {
                Tab.SCOPE -> ScopeScreen(vm)
                Tab.METER -> MeterScreen(vm)
                Tab.GENERATOR -> GeneratorScreen(vm)
                Tab.BODE -> BodeScreen(vm)
                Tab.TOOLS -> ToolsScreen(vm)
            }
        }
    }
}


@Composable
fun ScreenHeader(title: String, vm: AppViewModel) {
    val connection by vm.connection.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleLarge, color = Palette.text, modifier = Modifier.weight(1f))
        val c = connection
        if (c is Connection.Connected && c.demo) Tag("DEMO", Palette.warn)
        TextButton(onClick = { vm.disconnect() }) { Text("Disconnect", color = Palette.textDim) }
    }
}
