package org.openosc.android

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
import org.openosc.core.dsp.Measurement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * Every tab in demo mode on the window sizes that are not an upright phone: a tablet both
 * ways, an unfolded foldable and a phone on its side. Files land in app/build/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class LargeScreenshotTour(private val size: String) {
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

    /** The time base buttons keep their full size: a narrow column used to squeeze the last one away. */
    private fun checkTimeBase() {
        for (label in listOf("Slower time base", "Faster time base")) {
            compose.onNodeWithContentDescription(label).assertIsDisplayed().assertWidthIsAtLeast(28.dp).assertHeightIsAtLeast(36.dp)
        }
        val before = vm.engine.value!!.settings.value!!.timeScale
        compose.onNodeWithContentDescription("Faster time base").performClick()
        settle(600)
        check(vm.engine.value!!.settings.value!!.timeScale < before) { "the time base did not get faster" }
        compose.onNodeWithContentDescription("Slower time base").performClick()
        settle(600)
    }

    @Test
    fun tour() {
        shot("$size-0-connect")
        vm.connectDemo()
        val end = System.currentTimeMillis() + 20_000
        while (vm.processed.value == null) {
            check(System.currentTimeMillis() < end) { "no processed frame: ${vm.connection.value}" }
            settle(40)
        }
        settle(1500)
        shot("$size-1-scope")
        checkTimeBase()
        tap("Measure")
        vm.updateView { it.copy(measurements = listOf(Measurement.FREQ, Measurement.VPP, Measurement.RMS, Measurement.RISE)) }
        vm.updateProcessing { it.copy(fftChannel = 1) }
        settle(1500)
        shot("$size-2-scope-fft")
        vm.updateProcessing { it.copy(fftChannel = 0) }
        tab("METER")
        settle(2500)
        shot("$size-3-meter")
        tab("GENERATOR")
        shot("$size-4-generator")
        tab("BODE")
        tap("Run")
        settle(5000)
        shot("$size-5-bode")
        tap("Phone sweep · impedance")
        tap("Start sweep")
        val swept = System.currentTimeMillis() + 60_000
        while (vm.phoneSweep.value?.state?.value?.let { !it.running && it.samples.isNotEmpty() } != true) {
            check(System.currentTimeMillis() < swept) { "the phone sweep did not finish" }
            settle(200)
        }
        settle(500)
        shot("$size-5b-phone-sweep")
        tab("TOOLS")
        settle(1500)
        shot("$size-6-tools")
    }
}

@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-hdpi")
class TabletLandscapeScreenshotTour : LargeScreenshotTour("60-tablet-land")

@Config(sdk = [35], qualifiers = "w800dp-h1280dp-port-hdpi")
class TabletPortraitScreenshotTour : LargeScreenshotTour("61-tablet-port")

@Config(sdk = [35], qualifiers = "w673dp-h841dp-port-hdpi")
class FoldableScreenshotTour : LargeScreenshotTour("62-foldable")

@Config(sdk = [35], qualifiers = "w860dp-h400dp-land-xhdpi")
class PhoneLandscapeScreenshotTour : LargeScreenshotTour("63-phone-land")
