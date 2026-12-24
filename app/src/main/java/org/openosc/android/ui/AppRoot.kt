package org.openosc.android.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.openosc.android.AppViewModel
import org.openosc.android.Connection

enum class Tab(val label: String, val glyph: String) {
    SCOPE("Scope", "∿"), METER("Meter", "Ω"), GENERATOR("Generator", "≈"), BODE("Bode", "⟋"), TOOLS("Tools", "⚙")
}

@Composable
fun AppRoot(vm: AppViewModel) {
    CompositionLocalProvider(LocalScreen provides rememberScreen()) { AppContent(vm) }
}

@Composable
private fun AppContent(vm: AppViewModel) {
    val connection by vm.connection.collectAsState()
    val engine by vm.engine.collectAsState()
    var tab by rememberSaveable { mutableStateOf(Tab.SCOPE) }
    val connected = connection is Connection.Connected && engine != null
    val pip by vm.pip.collectAsState()
    val screen = LocalScreen.current

    if (pip) {
        PipView(vm)
        return
    }
    // The floating window follows the tab the user leaves from.
    LaunchedEffect(tab) {
        vm.activeTab.value = tab.name
        vm.pipContent.value = if (tab == Tab.METER) AppViewModel.PipContent.METER else AppViewModel.PipContent.SCOPE
    }
    LaunchedEffect(vm) { vm.tabRequests.collect { tab = Tab.valueOf(it) } }
    if (!connected) {
        ConnectScreen(vm)
        return
    }
    BackHandler(enabled = tab != Tab.SCOPE) { tab = Tab.SCOPE }
    HideStatusBar(screen.short && screen.landscape)

    val content = rememberMovable {
        when (tab) {
            Tab.SCOPE -> ScopeScreen(vm)
            Tab.METER -> MeterScreen(vm)
            Tab.GENERATOR -> GeneratorScreen(vm)
            Tab.BODE -> BodeScreen(vm)
            Tab.TOOLS -> ToolsScreen(vm)
        }
    }

    if (screen.rail) {
        Row(Modifier.fillMaxSize().background(Palette.background)) {
            SideRail(tab) { tab = it }
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.End)),
            ) { content() }
        }
        return
    }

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
        Box(Modifier.fillMaxSize().padding(inner)) { content() }
    }
}

/** The tabs at the side of a wide window, halfway up where the hands of a held tablet are. */
@Composable
private fun SideRail(tab: Tab, onSelect: (Tab) -> Unit) {
    NavigationRail(
        containerColor = Palette.surface,
        windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start),
    ) {
        Column(
            Modifier.fillMaxHeight().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            for (t in Tab.entries) {
                NavigationRailItem(
                    selected = t == tab,
                    onClick = { onSelect(t) },
                    modifier = Modifier.testTag("tab-${t.name}"),
                    icon = { Text(t.glyph, fontSize = 20.sp, fontWeight = FontWeight.Bold) },
                    label = { Text(t.label, fontSize = 11.sp) },
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = Palette.accent,
                        selectedTextColor = Palette.accent,
                        indicatorColor = Palette.accent.copy(alpha = 0.18f),
                        unselectedIconColor = Palette.textDim,
                        unselectedTextColor = Palette.textDim,
                    ),
                )
            }
        }
    }
}

/** On a phone on its side the status bar's height goes to the content; a swipe brings it back. */
@Composable
private fun HideStatusBar(hide: Boolean) {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window, hide) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.statusBars())
        }
        onDispose { if (hide) bars.show(WindowInsetsCompat.Type.statusBars()) }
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
