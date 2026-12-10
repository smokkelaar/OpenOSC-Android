package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.gen.ServoTester
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServoTesterTest {
    @Test
    fun widthFollowsTheFrequency() {
        assertEquals(50.0, ServoTester.frequencyFor(1.5e-3), 1e-9)
        assertEquals(75.0, ServoTester.frequencyFor(1.0e-3), 1e-9)
        assertEquals(1.234e-3, ServoTester.widthAt(ServoTester.frequencyFor(1.234e-3)), 1e-12)
        // Out of range widths are held at the limits, so the frame stays between 11 and 29 ms.
        assertEquals(ServoTester.FRACTION / ServoTester.MAX_WIDTH, ServoTester.frequencyFor(5e-3), 1e-9)
        assertTrue(1 / ServoTester.frequencyFor(ServoTester.MIN_WIDTH) > 10e-3)
        assertTrue(1 / ServoTester.frequencyFor(ServoTester.MAX_WIDTH) < 30e-3)
        val t = ServoTester.table()
        assertEquals(ServoTester.HIGH_POINTS, t.count { it > 0 })
        assertEquals(-100, ServoTester.position(1.0e-3))
        assertEquals(100, ServoTester.position(2.0e-3))
        for (k in 0..100) assertTrue(ServoTester.sweepWidth(k * 0.1) in 1.0e-3..2.0e-3)
        assertEquals(2.0e-3, ServoTester.sweepWidth(2.0), 1e-9)
    }

    @Test
    fun theDemoShowsThePulses(): Unit = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val session = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        val gen = org.openosc.core.gen.GeneratorControl(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            gen.startServo(1.2e-3)
            session.commands(listOf("DEMO:PART THRU"))
            engine.setChannelScale(1, 1.0)
            engine.setChannelOffset(1, -3.0)
            engine.setTimeScale(5e-3)
            engine.setTriggerLevel(1.6)
            kotlinx.coroutines.withTimeout(5000) { gen.state.first { it.shape == org.openosc.core.gen.GenShape.ARB && it.output } }
            kotlinx.coroutines.delay(500)
            val seq = engine.frame.value?.seq ?: 0
            val f = kotlinx.coroutines.withTimeout(8000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
            val tr = f.trace(1)!!
            val v = tr.min
            // The share of high samples is the duty: 7.5 % at any pulse width.
            val high = v.count { it > 1.6f }.toDouble() / v.size
            assertEquals(ServoTester.FRACTION, high, 0.01)
            // The pulse width from the first full pulse.
            val start = (1 until v.size).first { v[it - 1] < 1.6f && v[it] >= 1.6f }
            val end = (start until v.size).first { v[it] < 1.6f }
            assertEquals(1.2e-3, (end - start) * tr.dt, 0.05e-3)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
