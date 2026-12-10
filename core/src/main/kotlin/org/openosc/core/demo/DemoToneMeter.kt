package org.openosc.core.demo

import kotlinx.coroutines.delay
import org.openosc.core.bode.ToneMeter
import kotlin.math.hypot
import kotlin.math.min
import kotlin.random.Random

/**
 * The demo's microphone in front of a closed-box woofer: a second-order high-pass at 55 Hz
 * (Qtc 0.7) and a gentle first-order roll-off from 6 kHz, with a little room noise.
 */
class DemoToneMeter(private val random: Random = Random(11)) : ToneMeter {
    override suspend fun amplitude(freq: Double, minPeriods: Int): Double {
        delay(min(60.0, 1000.0 * minPeriods / freq).toLong())
        val x = freq / 55.0
        // High-pass: x² / (1 − x² + j·x/Q)
        val hp = x * x / hypot(1 - x * x, x / 0.7)
        val lp = 1 / hypot(1.0, freq / 6000.0)
        return 0.05 * hp * lp * (1 + 0.02 * random.nextDouble(-1.0, 1.0)) + 2e-5 * random.nextDouble()
    }
}
