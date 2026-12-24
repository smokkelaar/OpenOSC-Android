package org.openosc.android

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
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
 * A tour of the app in demo mode, rendered on the JVM (Robolectric native graphics) so CI can
 * publish pictures of every screen. Files land in app/build/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xxhdpi")
class ScreenshotTour {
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

    private fun shot(name: String) {
        pump()
        compose.onRoot().captureRoboImage("build/screenshots/$name.png")
    }

    /**
     * The test runs on Robolectric's main thread: run what the background work posted to the
     * main looper (view model coroutines), then let Compose catch up.
     */
    private fun pump() {
        ShadowLooper.idleMainLooper()
        compose.waitForIdle()
    }

    /** Lets the demo instrument stream for a while. */
    private fun settle(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            Thread.sleep(40)
            pump()
        }
    }

    private fun waitFor(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= end) {
                // What the screen showed, for the CI log, and a picture of it.
                val texts = try {
                    compose.onAllNodes(androidx.compose.ui.test.isRoot().not()).fetchSemanticsNodes()
                        .flatMap { n -> n.config.getOrNull(SemanticsProperties.Text)?.map { t -> t.text } ?: emptyList<String>() }
                        .distinct().take(60).joinToString(" | ")
                } catch (e: Throwable) {
                    "?"
                }
                try {
                    shot("zz-timeout-" + what.replace(Regex("[^A-Za-z0-9]+"), "-"))
                } catch (e: Throwable) {
                }
                error("Timed out waiting for $what (connection ${vm.connection.value}). On screen: $texts")
            }
            Thread.sleep(40)
            pump()
        }
    }

    private fun connectDemo() {
        vm.connectDemo()
        waitFor(20_000, "the first processed frame") { vm.processed.value != null }
        settle(1500)
    }

    private fun tab(name: String) {
        compose.onNodeWithTag("tab-$name").performClick()
        settle(1200)
    }

    @Test
    fun a_connect() {
        shot("00-connect")
    }

    @Test
    fun b_scope() {
        connectDemo()
        shot("01-scope")
        vm.updateView { it.copy(measurements = listOf(Measurement.FREQ, Measurement.VPP, Measurement.RMS, Measurement.RISE)) }
        vm.updateProcessing { it.copy(fftChannel = 1) }
        settle(1500)
        shot("02-scope-fft")
        vm.updateProcessing { it.copy(fftChannel = 0) }
        vm.updateView { it.copy(xy = true) }
        settle(1200)
        shot("03-scope-xy")
        vm.updateView { it.copy(xy = false) }
        compose.onNodeWithText("Checks").performScrollTo().performClick()
        compose.onNodeWithText("PWM, servo or fan signal").performScrollTo().performClick()
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        settle(2500)
        shot("04-scope-checks")
        compose.onNodeWithText("Close").performClick()
        // One-channel checks turn CH2 off; the eye and the CAN bus are on CH2.
        vm.engine.value?.setChannelEnabled(2, true)
        compose.onNodeWithText("Eye").performScrollTo().performClick()
        compose.onAllNodesWithText("CH2").onLast().performClick()
        settle(2500)
        shot("05-scope-eye")
        compose.onNodeWithText("Close").performClick()
        // RC step check on the demo's 1 µF behind 1 kΩ: τ should read about 1 ms.
        compose.onNodeWithText("Checks").performScrollTo().performClick()
        compose.onNodeWithText("RC step response").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("1k")
        compose.onNodeWithText("Generator: 100 Hz square").performScrollTo().performClick()
        settle(800)
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(8000, "a step fit") { compose.onAllNodesWithText("Time constant τ").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("06-scope-step")
        compose.onNodeWithText("Close").performClick()
        vm.engine.value?.setChannelEnabled(2, true)
        // CAN on the demo's CH2: the decoder lane under the trace and the frame list.
        compose.onNodeWithText("Decode").performScrollTo().performClick()
        compose.onAllNodesWithText("CAN").onLast().performScrollTo().performClick()
        waitFor(8000, "a CAN frame") { vm.processed.value?.decoded?.any { it.kind == org.openosc.core.dsp.DecodedKind.CHECKSUM } == true }
        settle(1500)
        shot("07-scope-can")
        compose.onNodeWithText("Close").performClick()
        // The odd-frame hunter learns the demo, then catches a dropout and shows that frame.
        vm.updateProcessing { it.copy(decoder = null) }
        vm.engine.value?.command("DEMO:SIG2 PWM")
        vm.engine.value?.setTriggerSource(1)
        vm.engine.value?.setTimeScale(1e-3)
        vm.engine.value?.setTriggerPosition(50.0)
        settle(800)
        compose.onNodeWithText("History & hunt").performScrollTo().performClick()
        compose.onNodeWithText("Hunt for odd frames").performScrollTo().performClick()
        waitFor(15000, "the hunter to learn") { vm.huntState.value.learning >= 1.0 && vm.huntState.value.checked > 30 }
        vm.engine.value?.command("DEMO:GLITCH 3")
        waitFor(8000, "an odd frame") { vm.huntState.value.findings.isNotEmpty() }
        vm.showFinding(vm.huntState.value.findings.first())
        compose.onNodeWithTag("hunt-status").performScrollTo()
        settle(1500)
        shot("08-scope-hunt")
        vm.showFinding(null)
        vm.setHunt(vm.hunt.value.copy(enabled = false))
        compose.onNodeWithText("Close").performClick()
        // Waterfall: the generator (through the demo's thru connection on CH1) steps up in frequency.
        vm.updateProcessing { it.copy(fftChannel = 1) }
        compose.onNodeWithText("FFT").performScrollTo().performClick()
        compose.onNodeWithText("Waterfall: the spectrum over time").performScrollTo().performClick()
        compose.onNodeWithText("Close").performClick()
        val eng = vm.engine.value!!
        eng.command("DEMO:PART THRU,1000")
        eng.command("OUTP ON")
        for (k in 0 until 40) {
            eng.command("SOUR:FREQ ${2000 + k * 500}")
            settle(250)
        }
        compose.onNodeWithTag("waterfall").assertExists()
        shot("09-scope-waterfall")
        eng.command("DEMO:PART OFF")
        vm.updateProcessing { it.copy(fftChannel = 0) }
        // Car start on the demo: battery dip, cranking speed and the weak cylinder.
        compose.onNodeWithText("Checks").performScrollTo().performClick()
        compose.onNodeWithText("Car start and compression").performScrollTo().performClick()
        compose.onNodeWithText("A start, one weak cylinder").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("4")
        compose.onNodeWithText("Arm").performScrollTo().performClick()
        waitFor(15000, "the start capture") { eng.status.value?.stopped == true && compose.onAllNodesWithText("Cranking speed").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10-scope-car-start")
        // Cable length: the demo's 30 m of open coax on the generator.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Cable length (TDR)").performScrollTo().performClick()
        compose.onNodeWithText("Generator: 100 kHz square").performScrollTo().performClick()
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the cable's echo") { compose.onAllNodesWithText("Mean of").fetchSemanticsNodes().isNotEmpty() }
        settle(2500)
        shot("10b-scope-cable")
        // Light flicker: the demo's cheap LED lamp.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Light flicker").performScrollTo().performClick()
        compose.onNodeWithText("Cheap LED lamp").performScrollTo().performClick()
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the flicker verdict") { compose.onAllNodesWithText("Stroboscopic visibility (SVM)").fetchSemanticsNodes().isNotEmpty() }
        settle(2000)
        shot("10c-scope-light")
        // Fuel injector: switch-on, the spike and the needle's bump.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Fuel injector").performScrollTo().performClick()
        compose.onNodeWithText("Good injector").performScrollTo().performClick()
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the injector verdict") { compose.onAllNodesWithText("Switch-off spike").fetchSemanticsNodes().isNotEmpty() }
        settle(2000)
        shot("10d-scope-injector")
        // Power-up of two rails: the demo board's 3.3 V rail dips while rising.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Power-up of supply rails").performScrollTo().performClick()
        compose.onNodeWithText("Load starts too early").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("3.3/1.8")
        compose.onNodeWithText("Arm").performScrollTo().performClick()
        waitFor(15000, "the power-up capture") { compose.onAllNodesWithText("CH1 monotonic").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10f-scope-powerup")
        // Mains quality through the demo's 230/12 V transformer, flat-topped.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Mains quality (transformer)").performScrollTo().performClick()
        compose.onNodeWithText("Flat-topped").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("230/12")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the mains verdict") { compose.onAllNodesWithText("Crest factor").fetchSemanticsNodes().isNotEmpty() }
        settle(2000)
        shot("10h-scope-mains")
        // A brushless motor with a shorted turn in phase A.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Brushless motor (back-EMF)").performScrollTo().performClick()
        compose.onNodeWithText("Shorted turn").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("14")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the motor verdict") { compose.onAllNodesWithText("phase A is weakest", substring = true).fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10i-scope-motor")
        // Pulse test of a coil that saturates.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Coil saturation (pulse test)").performScrollTo().performClick()
        compose.onNodeWithText("Coil that saturates").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("0.1/12")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the coil verdict") { compose.onAllNodesWithText("L halved at").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10j-scope-coil")
        // Battery internal resistance: the demo cell's load goes on and off while the scope rolls.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Battery internal resistance").performScrollTo().performClick()
        compose.onNodeWithText("2.2 Ω load switched on and off").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("2.2/3.9")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(25000, "the battery reading") { compose.onAllNodesWithText("Ohmic (load on)").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10k-scope-battery")
        // A buck converter whose control loop oscillates.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Switch-mode converter").performScrollTo().performClick()
        compose.onNodeWithText("Loop oscillates").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("12/5")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the switch-mode verdict") { compose.onAllNodesWithText("Control loop").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10l-scope-switcher")
        // The primary of an ignition coil: dwell, spike, spark line and the coil's ringing.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Ignition coil (primary)").performScrollTo().performClick()
        compose.onNodeWithText("Good coil").performScrollTo().performClick()
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the ignition verdict") { compose.onAllNodesWithText("Coil oscillations").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10m-scope-ignition")
        // Cam and crank: the demo engine's belt has jumped two teeth.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Cam and crank timing").performScrollTo().performClick()
        compose.onNodeWithText("Belt jumped two teeth").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("40")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the cam timing verdict") { compose.onAllNodesWithText("Against known-good").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10n-scope-camcrank")
        // A throttle sensor with a worn spot, swept while the scope rolls.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Potentiometer or position sensor").performScrollTo().performClick()
        compose.onNodeWithText("Worn track").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("5")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(25000, "the pot's dropout") { compose.onAllNodesWithText("Dropout at", substring = true).fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10o-scope-pot")
        // An amplifier whose output stage is under-biased.
        compose.onNodeWithText("Other check").performScrollTo().performClick()
        compose.onNodeWithText("Audio amplifier distortion").performScrollTo().performClick()
        compose.onNodeWithText("Bias too low").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("6")
        compose.onNodeWithText("Set up the scope").performScrollTo().performClick()
        waitFor(15000, "the amplifier verdict") { compose.onAllNodesWithText("Added by the amplifier").fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10p-scope-amplifier")
        compose.onNodeWithText("Close").performClick()
        // Let the panel go first: closing it turns the demo's check signals off, and that must
        // reach the instrument before the search's capture below.
        settle(500)
        // Search: one capture with a glitch on the 1 kHz sine; pulses above 1.5 V find it.
        val en = vm.engine.value!!
        // The checks leave CH1 at their own scale: back to the 1 V sine at 1 V/div, centred.
        en.setCoupling(1, false)
        en.setChannelScale(1, 1.0)
        en.setChannelOffset(1, 0.0)
        en.setTimeScale(1e-3)
        en.setTriggerMode("EDGE")
        en.setTriggerSource(1)
        en.setTriggerSlope(true)
        en.setTriggerLevel(0.0)
        en.setTriggerPosition(50.0)
        settle(600)
        // Enough glitch frames that the one the single capture keeps has one too.
        en.command("DEMO:GLITCH 30")
        en.single()
        waitFor(10000, "the single capture") { en.status.value?.stopped == true }
        settle(1500)
        compose.onNodeWithText("Search").performScrollTo().performClick()
        compose.onNodeWithText("Positive pulses").performScrollTo().performClick()
        compose.onAllNodes(hasSetTextAction()).onLast().performScrollTo().performTextInput("1.5")
        waitFor(8000, "a match") { compose.onAllNodesWithText("1 found", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("▶").performScrollTo().performClick()
        settle(1500)
        shot("10e-scope-search")
        compose.onNodeWithText("Close").performClick()
        // The glitch frames the search did not use would land in the jitter step's record.
        en.command("DEMO:GLITCH 0")
        // Jitter: the demo's spread-spectrum clock, one capture.
        compose.onNodeWithText("Jitter").performScrollTo().performClick()
        compose.onNodeWithText("Spread-spectrum").performScrollTo().performClick()
        waitFor(15000, "the timing analysis") { compose.onAllNodesWithText("Spread-spectrum clock", substring = true).fetchSemanticsNodes().isNotEmpty() }
        settle(1500)
        shot("10g-scope-jitter")
        compose.onNodeWithText("Close").performClick()
        en.run()
    }

    @Test
    fun b3_channel() {
        connectDemo()
        // CH1 on a 10 mV/A clamp behind a low-pass, with the cursors on the traces.
        vm.updateView { it.copy(cursors = CursorMode.TIME) }
        compose.onNodeWithText("CH1 1.0 V").performScrollTo().performClick()
        compose.onNodeWithText("10 mV/A").performScrollTo().performClick()
        compose.onNodeWithText("Low-pass").performScrollTo().performClick()
        settle(1500)
        org.junit.Assert.assertEquals("100 A", vm.view.value.quantity(1, 1.0))
        shot("09-scope-clamp")
        // A 1 kHz sine at the filter's corner: two passes take off 6 dB.
        val vpp = vm.processed.value!!.measurements[1]!![Measurement.VPP]!!
        org.junit.Assert.assertEquals(1.0, vpp, 0.15)
        vm.updateProcessing { it.copy(channelFilters = emptyMap()) }
        vm.updateView { it.copy(cursors = CursorMode.OFF, sensors = emptyMap()) }
        // The generator's 1 V sine is 0.707 V RMS: -3.01 dBV and -0.79 dBu.
        compose.onNodeWithText("Measure").performScrollTo().performClick()
        compose.onNodeWithText("dBu").performScrollTo().performClick()
        settle(800)
        org.junit.Assert.assertEquals("-0.79 dBu", vm.view.value.measured(1, Measurement.RMS, 0.70711))
        shot("09-scope-dbu")
        vm.updateView { it.copy(levels = LevelUnit.VOLT) }
        // High definition: the trace becomes one line of means.
        compose.onNodeWithText("Display").performScrollTo().performClick()
        vm.updateView { it.copy(hd = true, resolution = 1024) }
        waitFor(8000, "a frame of means") { vm.processed.value?.traces?.get(1)?.max == null && vm.processed.value?.source?.traces?.all { it.mean != null } == true }
        compose.onNodeWithText("High definition", substring = true).performScrollTo()
        shot("09-scope-hd")
        vm.updateView { it.copy(hd = false, resolution = 4096) }
    }

    @Test
    fun b2_protocols() {
        connectDemo()
        compose.onNodeWithText("Decode").performScrollTo().performClick()
        compose.onNodeWithText("More…").performScrollTo().performClick()
        settle(600)
        shot("08-scope-protocols")
        for ((name, text) in listOf("Modbus RTU" to "Unit 17", "SWD" to "read IDCODE")) {
            compose.onNodeWithText(name).performScrollTo().performClick()
            compose.onNodeWithText("Send one on the demo").performScrollTo().performClick()
            waitFor(8000, "$name on the demo") { vm.processed.value?.decoded?.any { it.note == text } == true }
            settle(1200)
            compose.onNodeWithText("Export CSV").performScrollTo()
            shot("08-scope-protocol-" + name.take(3).lowercase())
        }
        // A CAN database names what is on the bus.
        vm.loadDbc("BO_ 2024 Obd: 8 ECU\n SG_ Rpm : 31|16@0+ (0.25,0) [0|16383] \"rpm\" X\n".toByteArray())
        compose.onNodeWithText("CAN").performScrollTo().performClick()
        compose.onAllNodesWithText("CAN").onLast().performScrollTo().performClick()
        waitFor(8000, "the named message") { compose.onAllNodesWithText("Obd: Rpm", substring = true).fetchSemanticsNodes().isNotEmpty() }
        settle(800)
        compose.onNodeWithText("Remove .dbc").performScrollTo()
        shot("08-scope-dbc")
        vm.clearDbc()
        vm.updateProcessing { it.copy(decoder = null) }
        vm.engine.value?.command("DEMO:SIG2 PWM")
    }

    @Test
    fun c_meter() {
        connectDemo()
        tab("METER")
        settle(2500)
        shot("10-meter")
        vm.assistant.update { it.copy(sort = org.openosc.core.dmm.ToleranceCheck(1.0, 5.0)) }
        compose.onNodeWithText("Sort parts").performScrollTo()
        settle(2500)
        shot("11-meter-sorting")
        compose.onNodeWithText("Battery capacity test").performScrollTo()
        settle(500)
        shot("12-meter-battery")
        vm.assistant.update { it.copy(sort = null) }

        // A pressure transmitter on the current range: 15.23 mA is 11.2 bar.
        val meter = vm.meter.value!!
        meter.select(org.openosc.core.dmm.MeterFunction.ADC)
        waitFor(8000, "the current range") { vm.assistant.view.value.reading?.function == org.openosc.core.dmm.MeterFunction.ADC }
        compose.onNodeWithText("Current loop").performScrollTo().performClick()
        compose.onNodeWithText("0–16 bar").performScrollTo().performClick()
        waitFor(8000, "the pressure") { vm.assistant.view.value.unit == "bar" }
        settle(1500)
        org.junit.Assert.assertEquals(11.23, vm.assistant.view.value.value!!, 0.1)
        compose.onNodeWithText("Current loop").performScrollTo()
        shot("13-meter-loop")
        // An NTC on Ω, in °F.
        meter.select(org.openosc.core.dmm.MeterFunction.OHM)
        waitFor(8000, "the resistance range") { vm.assistant.view.value.reading?.function == org.openosc.core.dmm.MeterFunction.OHM }
        compose.onNodeWithText("NTC").performScrollTo().performClick()
        vm.setFahrenheit(true)
        waitFor(8000, "the temperature") { vm.assistant.view.value.unit == "°F" }
        vm.assistant.startEvents(50.0, above = true)
        settle(1500)
        compose.onNodeWithText("Count and time events").performScrollTo()
        settle(500)
        shot("14-meter-ntc-events")
        vm.assistant.clearEvents()
        vm.setFahrenheit(false)
        vm.setConversion(org.openosc.core.dmm.Conversion())
    }

    @Test
    fun d_generator() {
        connectDemo()
        tab("GENERATOR")
        shot("20-generator")
        compose.onNodeWithText("Arbitrary waveform").performScrollTo()
        settle(500)
        shot("21-generator-arb")
        compose.onNodeWithText("Serial message").performScrollTo().performClick()
        settle(500)
        compose.onNodeWithTag("serial-message").performScrollTo()
        shot("21-generator-serial")
        compose.onNodeWithText("Load and play").performScrollTo().performClick()
        waitFor(8000, "the message to play") { compose.onAllNodesWithText("Playing", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Component tester").performScrollTo()
        compose.onNodeWithText("Set up and start").performScrollTo().performClick()
        settle(4000)
        compose.onNodeWithTag("component-curve").performScrollTo()
        shot("22-component-tester")
        compose.onNodeWithText("Silicon diode").performScrollTo().performClick()
        settle(3000)
        compose.onNodeWithTag("component-curve").performScrollTo()
        shot("23-component-tester-diode")
        // Servo tester: the pulse table on the generator, moved to 1.0 ms.
        compose.onNodeWithText("Start at 1.5 ms (centre)").performScrollTo().performClick()
        waitFor(8000, "the servo pulses") { vm.generator.value?.state?.value?.let { it.shape == org.openosc.core.gen.GenShape.ARB && it.output } == true }
        compose.onNodeWithText("1.0 ms").performScrollTo().performClick()
        settle(1000)
        compose.onNodeWithText("Stop the pulses").performScrollTo()
        settle(500)
        shot("24-servo-tester")
    }

    @Test
    fun e_bode() {
        connectDemo()
        tab("BODE")
        compose.onNodeWithText("Run").performClick()
        settle(5000)
        shot("30-bode")
        // The phone-driven sweep: the demo's 1 kHz low-pass, then a woofer's impedance curve.
        compose.onNodeWithText("Phone sweep · impedance").performClick()
        compose.onNodeWithText("Start sweep").performScrollTo().performClick()
        waitFor(90_000, "the phone sweep") { vm.phoneSweep.value?.state?.value?.let { !it.running && it.samples.isNotEmpty() } == true }
        settle(800)
        shot("31-phone-bode")
        compose.onNodeWithText("Setup").performScrollTo().performClick()
        compose.onNodeWithText("Impedance").performScrollTo().performClick()
        compose.onNodeWithText("10 Hz – 1 kHz").performScrollTo().performClick()
        compose.onNodeWithText("Start sweep").performScrollTo().performClick()
        settle(500)
        waitFor(90_000, "the impedance sweep") { vm.phoneSweep.value?.state?.value?.let { !it.running && it.samples.isNotEmpty() } == true }
        settle(800)
        compose.onNodeWithTag("impedance-plot").performScrollTo()
        shot("32-impedance-speaker")
        compose.onNodeWithText("Setup").performScrollTo().performClick()
        compose.onNodeWithText("Acoustic (microphone)").performScrollTo().performClick()
        compose.onNodeWithText("Start sweep").performScrollTo().performClick()
        settle(500)
        waitFor(90_000, "the acoustic sweep") { vm.phoneSweep.value?.state?.value?.let { !it.running && it.samples.isNotEmpty() } == true }
        settle(800)
        compose.onNodeWithTag("phone-bode-plot").performScrollTo()
        shot("33-acoustic-woofer")
    }

    @Test
    fun f_tools() {
        connectDemo()
        tab("TOOLS")
        shot("40-tools")
        compose.onNodeWithText("Files on the meter").performScrollTo()
        settle(1500)
        shot("41-tools-files")
        compose.onNodeWithText("SCPI console").performScrollTo()
        settle(500)
        shot("42-tools-console")
        // A guided test procedure on the demo: the first step (5 V rail) reads the demo DMM.
        compose.onNodeWithText("Test procedure").performScrollTo()
        compose.onNodeWithText("Start").performScrollTo().performClick()
        settle(4000)
        compose.onNodeWithTag("test-step").performScrollTo()
        shot("43-test-procedure")
        compose.onNodeWithText("Stop").performScrollTo().performClick()
        // Live view in a browser: start the server, read the JSON a browser would poll.
        vm.setLiveShare(true)
        compose.onNodeWithText("Show on a computer").performScrollTo()
        settle(1500)
        shot("44-live-share")
        val url = java.net.URL(vm.liveUrls.value.first().substringBefore(' '))
        val data = java.net.URL("http://127.0.0.1:${url.port}/data?${url.query}").readText()
        check(data.contains("\"traces\":[{")) { "live data: ${data.take(300)}" }
        val denied = (java.net.URL("http://127.0.0.1:${url.port}/data").openConnection() as java.net.HttpURLConnection).responseCode
        check(denied == 403) { "no key gave $denied" }
        // The user's own password: the address carries it and stays the same.
        vm.setLiveAccess(org.openosc.core.share.LiveAccess.FIXED)
        check(vm.setLiveKey("bench-42")) { "bench-42 refused" }
        check(!vm.setLiveKey("a b")) { "a key with a space taken" }
        settle(800)
        check(vm.liveUrls.value.first().substringBefore(' ').endsWith("/?t=bench-42")) { "own key: ${vm.liveUrls.value}" }
        compose.onNodeWithText("Show on a computer").performScrollTo()
        shot("45-live-share-own-password")
        // No password: the plain address, a warning on the card.
        vm.setLiveAccess(org.openosc.core.share.LiveAccess.OPEN)
        settle(800)
        val open = java.net.URL(vm.liveUrls.value.first().substringBefore(' '))
        check(open.query == null) { "open: ${vm.liveUrls.value}" }
        val plain = (java.net.URL("http://127.0.0.1:${open.port}/data").openConnection() as java.net.HttpURLConnection).responseCode
        check(plain == 200) { "open share gave $plain" }
        compose.onNodeWithText("anyone on this network", substring = true).performScrollTo()
        shot("46-live-share-no-password")
        vm.setLiveAccess(org.openosc.core.share.LiveAccess.RANDOM)
        vm.setLiveShare(false)
    }
}
