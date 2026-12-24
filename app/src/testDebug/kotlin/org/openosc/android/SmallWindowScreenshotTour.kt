package org.openosc.android

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openosc.android.ui.AppRoot
import org.openosc.android.ui.OpenOscTheme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * The scope in a small split-screen window, with every panel opened once: what is left for the
 * trace is then only a strip, and it must still draw.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
abstract class SmallWindowScreenshotTour(private val size: String) {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var vm: AppViewModel

    @Before
    fun setUp() {
        vm = AppViewModel(ApplicationProvider.getApplicationContext())
        compose.setContent { OpenOscTheme { AppRoot(vm) } }
    }

    @After
    fun tearDown() {
        vm.disconnect()
    }

    private fun pump() {
        ShadowLooper.idleMainLooper()
        compose.waitForIdle()
    }

    private fun settle(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            Thread.sleep(40)
            pump()
        }
    }

    private fun shot(name: String) {
        pump()
        compose.onRoot().captureRoboImage("build/screenshots/$name.png")
    }

    /** Clicks a button, scrolling to it first where the layout scrolls. */
    private fun tap(text: String) {
        val node = compose.onNodeWithText(text)
        if (compose.onAllNodes(hasText(text) and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes().isNotEmpty()) node.performScrollTo()
        node.performClick()
    }

    private fun tab(name: String) {
        compose.onNodeWithTag("tab-$name").performClick()
        settle(1200)
    }

    @Test
    fun tour() {
        vm.connectDemo()
        val end = System.currentTimeMillis() + 20_000
        while (vm.processed.value == null) {
            check(System.currentTimeMillis() < end) { "no processed frame: ${vm.connection.value}" }
            settle(40)
        }
        settle(1000)
        shot("$size-1-scope")
        for (panel in listOf("Math", "FFT", "Decode", "Cursors", "Measure", "Search", "Jitter", "Checks", "Eye", "Power", "History & hunt", "Display")) {
            tap(panel)
            settle(400)
            compose.onNodeWithTag("waveform").assertIsDisplayed().assertHeightIsAtLeast(40.dp)
            if (panel == "Eye") shot("$size-2-panel")
            tap("Close")
            settle(100)
        }
        vm.updateProcessing { it.copy(fftChannel = 1) }
        settle(1000)
        shot("$size-3-fft")
        vm.updateProcessing { it.copy(fftChannel = 0) }
        for (name in listOf("METER", "GENERATOR", "BODE", "TOOLS")) tab(name)
    }
}

@Config(sdk = [35], qualifiers = "w412dp-h420dp-port-hdpi")
class HalfPhoneScreenshotTour : SmallWindowScreenshotTour("64-half-phone")

@Config(sdk = [35], qualifiers = "w360dp-h640dp-port-hdpi")
class NarrowScreenshotTour : SmallWindowScreenshotTour("65-narrow")
