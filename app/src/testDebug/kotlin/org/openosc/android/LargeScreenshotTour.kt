package org.openosc.android

import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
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
import kotlin.math.roundToInt

/**
 * Every tab in demo mode on the window sizes that are not an upright phone: a tablet both
 * ways, an unfolded foldable and a phone on its side. Files land in app/build/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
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

    /** Mouse wheel and keyboard, as on a tablet with a keyboard cover. */
    private fun checkMouseAndKeyboard() {
        val e = vm.engine.value!!
        fun expect(what: String, value: () -> Any?, action: () -> Unit) {
            val before = value()
            action()
            settle(600)
            check(value() != before) { "$what changed nothing: $before" }
        }
        val time = { e.settings.value!!.timeScale }
        val volts = { e.settings.value!!.channel(1).scale }
        fun wheel(delta: Float) = compose.onNodeWithTag("waveform").performMouseInput { moveTo(center); scroll(delta) }
        expect("the wheel", time) { wheel(-1f) }
        expect("the wheel back", time) { wheel(1f) }
        fun key(code: Int, ctrl: Boolean = false) = check(vm.onKeyboard(code, ctrl)) { "key $code not used" }
        expect("+", time) { key(KeyEvent.KEYCODE_EQUALS) }
        expect("−", time) { key(KeyEvent.KEYCODE_MINUS) }
        key(KeyEvent.KEYCODE_1)
        expect("Page Up", volts) { key(KeyEvent.KEYCODE_PAGE_UP) }
        expect("Page Down", volts) { key(KeyEvent.KEYCODE_PAGE_DOWN) }
        expect("Ctrl+2", { vm.activeTab.value }) { key(KeyEvent.KEYCODE_2, ctrl = true) }
        expect("Ctrl+1", { vm.activeTab.value }) { key(KeyEvent.KEYCODE_1, ctrl = true) }
        check(vm.activeTab.value == "SCOPE") { "on ${vm.activeTab.value}" }
    }

    /** Holding a position button keeps stepping, a tap makes one step. */
    private fun checkHeldButton() {
        val e = vm.engine.value!!
        val plus = compose.onAllNodesWithContentDescription("Position up")
        if (plus.fetchSemanticsNodes().isEmpty()) return // the phone layout has no knobs
        fun steps() = (e.settings.value!!.channel(1).let { it.offset / (it.scale / 5) }).roundToInt()
        val start = steps()
        plus[0].performClick()
        settle(600)
        check(steps() == start + 1) { "a tap went from $start to ${steps()}" }
        plus[0].performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1500)
        plus[0].performTouchInput { up() }
        settle(400)
        val held = steps()
        check(held >= start + 4) { "holding went from ${start + 1} to $held" }
        settle(600)
        check(steps() == held) { "still stepping after the release" }
        e.setChannelOffset(1, 0.0)
        settle(400)
    }

    /** A stopped record: the wheel zooms into it, a drag pans it, a double-tap leaves the zoom. */
    private fun checkStoppedGestures() {
        val e = vm.engine.value!!
        val plot = compose.onNodeWithTag("waveform")
        val trigger = e.settings.value!!.triggerPosition
        e.stopAcquisition()
        settle(1500)
        check(e.status.value?.stopped == true) { "not stopped" }
        plot.performMouseInput { moveTo(center); scroll(-1f) }
        settle(300)
        val zoomed = checkNotNull(vm.localWindow.value) { "the wheel did not zoom: stopped ${e.status.value?.stopped}, time/div ${e.settings.value?.timeScale}" }
        plot.performTouchInput { swipe(center, center + Offset(width * 0.2f, 0f), 200) }
        settle(300)
        val panned = checkNotNull(vm.localWindow.value) { "the drag left the zoom" }
        check(panned.first < zoomed.first) { "the drag did not pan: $zoomed to $panned" }
        check(e.settings.value!!.triggerPosition == trigger) { "the drag moved the trigger of a stopped scope" }
        plot.performTouchInput { doubleClick(center) }
        settle(600)
        check(vm.localWindow.value == null) { "the double-tap kept the zoom" }
        e.run()
        settle(800)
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
        checkMouseAndKeyboard()
        checkHeldButton()
        checkStoppedGestures()
        tap("Measure")
        vm.updateView { it.copy(measurements = listOf(Measurement.FREQ, Measurement.VPP, Measurement.RMS, Measurement.RISE)) }
        vm.updateProcessing { it.copy(fftChannel = 1) }
        settle(1500)
        shot("$size-2-scope-fft")
        vm.updateProcessing { it.copy(fftChannel = 0) }
        vm.updateView { it.copy(controlsLeft = true) }
        settle(800)
        shot("$size-2b-scope-left")
        vm.updateView { it.copy(controlsLeft = false) }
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

@Config(sdk = [35], qualifiers = "w1720dp-h960dp-land-mdpi")
class DesktopScreenshotTour : LargeScreenshotTour("66-desktop")
