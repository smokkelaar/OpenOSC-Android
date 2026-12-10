package org.openosc.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import org.openosc.core.model.ChannelSettings
import org.openosc.core.model.ScopeSettings
import org.openosc.core.model.Sweep
import org.openosc.core.scope.ScopeSetup
import kotlin.test.Test
import kotlin.test.assertEquals

class ScopeSetupsTest {
    @Test
    fun roundTrip() {
        val s = ScopeSettings(
            timeScale = 20e-6, triggerPosition = 10.0, triggerSource = 2, triggerRising = false, triggerLevel = 1.65,
            triggerMode = "PULS", triggerWhen = "GT", triggerTimeLow = 5e-6, noiseReject = true, rollAllowed = false,
            channels = listOf(ChannelSettings(true, true, 10.0, 2.0, -1.0), ChannelSettings(false, false, 1.0, 0.5, 0.25)),
        )
        val setup = ScopeSetup("CAN on the car | OBD", s, Sweep.NORMAL)
        val back = ScopeSetup.decode(setup.encode())!!
        assertEquals("CAN on the car / OBD", back.name)
        assertEquals(s.copy(timeOffset = back.settings.timeOffset), back.settings)
        assertEquals(Sweep.NORMAL, back.sweep)
        val list = ScopeSetup.decodeAll(ScopeSetup.encodeAll(listOf(setup, setup.copy(name = "Two"))))
        assertEquals(listOf("CAN on the car / OBD", "Two"), list.map { it.name })
        assertEquals(emptyList(), ScopeSetup.decodeAll("garbage\n|x=1"))
    }

    @Test
    fun appliesToTheDemo(): Unit = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val session = org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument())
        val engine = org.openosc.core.scope.ScopeEngine(session, scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            val s = engine.settings.value!!.let {
                it.copy(timeScale = 50e-6, triggerPosition = 25.0, triggerLevel = 0.5, channels = listOf(it.channel(1).copy(scale = 0.5), it.channel(2).copy(enabled = false)))
            }
            ScopeSetup("x", s, null).apply(engine)
            val got = kotlinx.coroutines.withTimeout(5000) {
                engine.settings.first { it != null && it.timeScale == 50e-6 && it.channel(1).scale == 0.5 && !it.channel(2).enabled && it.triggerPosition == 25.0 }
            }!!
            assertEquals(0.5, got.triggerLevel!!, 0.05)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}
