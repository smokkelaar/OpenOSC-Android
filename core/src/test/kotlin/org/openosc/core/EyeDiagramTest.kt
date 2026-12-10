package org.openosc.core

import org.openosc.core.analysis.EyeDiagram
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EyeDiagramTest {
    /** Random NRZ bits at 9600 bit/s, 0..3.3 V, 20 samples per bit, with noise. */
    private fun nrz(bits: Int, jitter: Double, rng: Random = Random(7)): Pair<FloatArray, Double> {
        val rate = 9600.0
        val spb = 20
        val dt = 1 / (rate * spb)
        val data = BooleanArray(bits) { rng.nextBoolean() }
        val v = FloatArray(bits * spb)
        for (k in v.indices) {
            val t = k * dt + jitter * rng.nextDouble(-1.0, 1.0)
            val b = (t * rate).toInt().coerceIn(0, bits - 1)
            v[k] = (if (data[b]) 3.3f else 0f) + (0.03 * rng.nextDouble(-1.0, 1.0)).toFloat()
        }
        return v to dt
    }

    @Test
    fun recoversRateAndOpening() {
        val (v, dt) = nrz(400, 0.0)
        val eye = assertNotNull(EyeDiagram.build(v, dt, null))
        assertEquals(9600.0, eye.bitRate, 9600.0 * 0.02)
        assertTrue(eye.eyeHeight > 3.0, "eye height ${eye.eyeHeight}")
        assertTrue(eye.jitterPp < 0.15 / 9600, "jitter ${eye.jitterPp}")
        assertTrue(eye.maxHits > 0)
        // Given the rate, the same.
        val given = assertNotNull(EyeDiagram.build(v, dt, 9600.0))
        assertEquals(9600.0, given.bitRate, 1e-9)
    }

    @Test
    fun jitterNarrowsTheEye() {
        val (v, dt) = nrz(400, 0.15 / 9600)
        val eye = assertNotNull(EyeDiagram.build(v, dt, 9600.0))
        assertTrue(eye.jitterPp > 0.1 / 9600, "jitter ${eye.jitterPp}")
        assertTrue(eye.eyeWidth < 0.9 / 9600)
    }
}
