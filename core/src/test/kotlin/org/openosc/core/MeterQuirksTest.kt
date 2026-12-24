package org.openosc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openosc.core.demo.DemoInstrument
import org.openosc.core.model.Sweep
import org.openosc.core.scope.ScopeEngine
import org.openosc.core.scpi.ScpiSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Habits of the meter that tripped up other apps, handled in the engine. */
class MeterQuirksTest {
    private fun withEngine(block: suspend (ScopeEngine) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = ScopeEngine(ScpiSession(DemoInstrument()), scope)
        try {
            engine.start()
            withTimeout(5000) { engine.frame.first { it != null } }
            withTimeout(5000) { engine.status.first { it != null } }
            block(engine)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    @Test
    fun channelNamesAreSwappedInEveryPosition() {
        assertEquals("CHAN2:SCAL 1", ScopeEngine.swapChannelNames("CHAN1:SCAL 1"))
        assertEquals("TRIG:EDGE:SOUR CHAN1", ScopeEngine.swapChannelNames("TRIG:EDGE:SOUR CHAN2"))
        assertEquals("X CHAN2,CHAN1", ScopeEngine.swapChannelNames("X CHAN1,CHAN2"))
        assertEquals("TIM:SCAL 0.001", ScopeEngine.swapChannelNames("TIM:SCAL 0.001"))
    }

    @Test
    fun paddingIsALongRunOfZerosAtTheEnd() {
        val data = ByteArray(1000) { 1 }
        assertFalse(ScopeEngine.endsInPadding(data))
        data.fill(0, 936, 1000)
        assertTrue(ScopeEngine.endsInPadding(data))
        data[999] = 1
        assertFalse(ScopeEngine.endsInPadding(data))
        assertFalse(ScopeEngine.endsInPadding(ByteArray(100)))
    }

    @Test
    fun runAfterSinglePutsTheSweepBack() = withEngine { e ->
        e.setSweep(Sweep.NORMAL)
        delay(300)
        e.single()
        withTimeout(5000) { e.status.first { it!!.stopped } }
        delay(600)
        assertEquals(Sweep.SINGLE, e.status.value!!.sweep)
        e.run()
        delay(900) // Two status polls: this is the meter's own answer.
        assertEquals(Sweep.NORMAL, e.status.value!!.sweep)
        assertFalse(e.status.value!!.stopped)
    }

    @Test
    fun aSweepChosenAfterSingleIsKept() = withEngine { e ->
        e.setSweep(Sweep.NORMAL)
        delay(300)
        e.single()
        withTimeout(5000) { e.status.first { it!!.stopped } }
        e.setSweep(Sweep.AUTO)
        e.run()
        delay(900)
        assertEquals(Sweep.AUTO, e.status.value!!.sweep)
    }

    @Test
    fun autoSetupEndsAndFramesGoOn() = withEngine { e ->
        e.autoSetup()
        withTimeout(5000) { e.autoSetupRunning.first { it } }
        withTimeout(5000) { e.autoSetupRunning.first { !it } }
        val seq = e.frame.value!!.seq
        withTimeout(5000) { e.frame.first { it!!.seq > seq } }
    }

    @Test
    fun channelsFollowTheMetersSwap() = withEngine { e ->
        e.setChannelScale(1, 0.2)
        e.setChannelScale(2, 2.0)
        withTimeout(5000) { e.settings.first { it!!.channel(1).scale == 0.2 && it.channel(2).scale == 2.0 } }
        e.command("SYST:SET \"display.swap_channels\",ON")
        withTimeout(9000) { e.swapped.first { it } }
        withTimeout(5000) { e.settings.first { it!!.channel(1).scale == 2.0 && it.channel(2).scale == 0.2 } }
        // A setting made in the app reaches the channel with that name.
        e.setChannelScale(1, 1.0)
        delay(1500)
        assertEquals(1.0, e.settings.value!!.channel(1).scale)
        assertEquals(0.2, e.settings.value!!.channel(2).scale)
        assertEquals(listOf(1, 2), e.frame.value!!.traces.map { it.channel })
    }
}
