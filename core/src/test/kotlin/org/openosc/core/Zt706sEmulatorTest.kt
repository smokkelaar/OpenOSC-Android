package org.openosc.core

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.openosc.core.dmm.MeterControl
import org.openosc.core.dmm.MeterFunction
import org.openosc.core.gen.GenShape
import org.openosc.core.gen.GeneratorControl
import org.openosc.core.scope.ScopeEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The app's core against the firmware emulator built as the ZT706S (OPENOSC_BOARD=706): its
 * generator module sets volts (`GEN=SERIAL`, no DAC presets) and its DMM counts to 66000. Runs
 * when OPENOSC_EMULATOR_706 names that binary; skipped otherwise.
 */
class Zt706sEmulatorTest : EmulatorHarness("OPENOSC_EMULATOR_706", "openosc.emulator706") {
    @Test
    fun answersAsTheZt706s() = runBlocking {
        val s = session()
        val cap = s.query("SYST:CAP?")!!
        assertTrue(cap.contains("MODEL=ZT706S") && cap.contains("GEN=SERIAL") && cap.contains("DMM=66000"), cap)
        s.close()
    }

    /** Volts instead of presets; the module's limits refused in words, the meter keeping its setting. */
    @Test
    fun generatorSetsVolts() = runBlocking {
        val s = tracedSession()
        val errors = errorsOf(s)
        val g = GeneratorControl(s, scope)
        g.refresh()
        expect("the generator's model", 5000) { g.hasAmplitude.first { it != null } }
        assertEquals(true, g.hasAmplitude.value)
        val st = expect("the amplitude", 5000) { g.state.first { it.amplitude != null } }
        assertEquals(3.0, st.amplitude!!, 1e-9) // The factory default.
        assertEquals(null, st.level)

        g.setAmplitude(2.0 + 0.1) // As the screen's +0.1 V step adds it.
        expect("2.1 V", 5000) { g.state.first { it.amplitude == 2.1 } }
        g.setFrequency(5e6) // A sine the module plays.
        expect("5 MHz", 5000) { g.state.first { it.frequency == 5e6 } }
        g.setShape(GenShape.SQUARE) // Its square stops at 2 MHz: refused with the other settings as they are.
        val refused = expect("the refusal", 5000) { g.message.first { it != null } }!!
        assertTrue(refused.contains("-221"), refused)
        expect("still a sine", 5000) { g.state.first { it.shape == GenShape.SINE } }
        g.setFrequency(1e3)
        g.setShape(GenShape.SQUARE)
        g.setDuty(30.0)
        expect("a 30 % square", 5000) { g.message.first { it == null } }
        expect("a 30 % square read back", 5000) { g.state.first { it.shape == GenShape.SQUARE && it.duty == 30.0 } }
        g.setOutput(true)
        expect("the output on", 5000) { g.state.first { it.output } }
        assertEquals(emptyList(), errors.toList())
    }

    @Test
    fun meterAndScopeOnTheZt706s() = runBlocking {
        val session = session()
        val engine = ScopeEngine(session, scope)
        val meter = MeterControl(session, scope)
        engine.start()
        expect("a frame", 5000) { engine.frame.first { it != null } }
        meter.start()
        val dc = expect("a reading", 5000) { meter.reading.first { it?.value != null } }!!
        assertEquals(MeterFunction.VDC, dc.function)
        assertEquals(5.0123, dc.value!!, 0.005) // 66000 counts: four decimals on the 6.6 V range.
        meter.stop()
        engine.stop()
    }
}
