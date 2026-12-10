package org.openosc.core

import org.openosc.core.analysis.EventSearch
import org.openosc.core.analysis.EventSearch.Condition
import org.openosc.core.analysis.EventSearch.Kind
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class EventSearchTest {
    private val rnd = Random(5)

    /**
     * 1 µs per sample: pulses 10 µs high every 50 µs, except one 30 µs pulse at 500 µs, a runt
     * (to 1.2 V of 3.3) at 1000 µs and a missing pulse (a gap) at 1500 µs.
     */
    private fun signal(): FloatArray = FloatArray(2000) { i ->
        val k = i / 50
        val x = i % 50
        val v = when {
            k == 10 -> if (x < 30) 3.3 else 0.0
            k == 20 -> if (x < 10) 1.2 else 0.0
            k == 30 -> 0.0
            else -> if (x < 10) 3.3 else 0.0
        }
        (v + 0.02 * rnd.nextDouble(-1.0, 1.0)).toFloat()
    }

    @Test
    fun pulsesEdgesRuntsAndGaps() {
        val v = signal()
        val dt = 1e-6
        val all = EventSearch.search(v, 0.0, dt, Kind.POSITIVE)
        assertNotNull(all)
        // 40 periods, less the runt (it stays below the middle), the missing one and the first,
        // which starts before the record.
        assertEquals(37, all.total)
        val wide = EventSearch.search(v, 0.0, dt, Kind.POSITIVE, condition = Condition.WIDER, limit = 15e-6)!!
        assertEquals(1, wide.total)
        assertEquals(500e-6, wide.events[0].t, 1e-6)
        assertEquals(30e-6, wide.events[0].width!!, 1e-6)
        val runt = EventSearch.search(v, 0.0, dt, Kind.RUNT)!!
        assertEquals(1, runt.total, runt.toString())
        assertEquals(1000e-6, runt.events[0].t, 1e-6)
        assertEquals(1.2, runt.events[0].peak!!, 0.05)
        val gaps = EventSearch.search(v, 0.0, dt, Kind.GAP, condition = Condition.WIDER, limit = 60e-6)!!
        // Before the runt (it has no edge at the middle level) and the missing pulse.
        assertEquals(2, gaps.total, gaps.toString())
        val rising = EventSearch.search(v, 0.0, dt, Kind.RISING)!!
        assertEquals(37, rising.total)
        val narrow = EventSearch.search(v, 0.0, dt, Kind.NEGATIVE, condition = Condition.NARROWER, limit = 30e-6)!!
        assertEquals(1, narrow.total, narrow.toString())
        assertEquals(20e-6, narrow.events[0].width!!, 1e-6)
    }
}
