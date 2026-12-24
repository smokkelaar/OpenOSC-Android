package org.openosc.core.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Digital filters for the math channel, run forward and then backward over the record so they
 * shift nothing in time (zero phase): a filtered edge stays where the raw one is. Second-order
 * Butterworth low- and high-pass (fourth order in effect, from the two passes) and a notch for
 * mains hum, from the RBJ audio-EQ biquads.
 */
object Filters {
    /** b0, b1, b2, a1, a2 with a0 = 1. */
    class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        val dcGain: Double get() = (b0 + b1 + b2) / (1 + a1 + a2)
    }

    private fun normalise(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
        Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)

    fun lowPass(f0: Double, fs: Double, q: Double = 0.7071): Biquad {
        val w = 2 * PI * f0 / fs
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        return normalise((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + alpha, -2 * c, 1 - alpha)
    }

    fun highPass(f0: Double, fs: Double, q: Double = 0.7071): Biquad {
        val w = 2 * PI * f0 / fs
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        return normalise((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha)
    }

    fun notch(f0: Double, fs: Double, q: Double = 8.0): Biquad {
        val w = 2 * PI * f0 / fs
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        return normalise(1.0, -2 * c, 1.0, 1 + alpha, -2 * c, 1 - alpha)
    }

    /** One pass in place, started in the steady state of the first sample so there is no start-up step. */
    private fun pass(x: DoubleArray, f: Biquad, backward: Boolean) {
        val n = x.size
        if (n == 0) return
        val first = if (backward) x[n - 1] else x[0]
        val y0 = f.dcGain * first
        var z1 = y0 - f.b0 * first
        var z2 = f.b2 * first - f.a2 * y0
        for (k in 0 until n) {
            val i = if (backward) n - 1 - k else k
            val xi = x[i]
            val y = f.b0 * xi + z1
            z1 = f.b1 * xi - f.a1 * y + z2
            z2 = f.b2 * xi - f.a2 * y
            x[i] = y
        }
    }

    /** [x] filtered forward and backward; null when [f0] is not below 45 % of the sample rate. */
    fun zeroPhase(x: FloatArray, dt: Double, f0: Double, kind: MathOperation): FloatArray? {
        val fs = 1 / dt
        if (f0 <= 0 || f0 >= 0.45 * fs || x.isEmpty()) return null
        val f = when (kind) {
            MathOperation.LOWPASS -> lowPass(f0, fs)
            MathOperation.HIGHPASS -> highPass(f0, fs)
            MathOperation.NOTCH -> notch(f0, fs)
            else -> return null
        }
        // The filter needs a few periods to settle. The record is mirrored at both ends, so most
        // of that happens outside it. Mirroring adds no level the record does not have.
        val n = x.size
        val settle = (if (kind == MathOperation.NOTCH) 10 else 3) * fs / f0
        val pad = settle.coerceAtMost(n - 1.0).toInt()
        val d = DoubleArray(n + 2 * pad) { i ->
            val k = i - pad
            when {
                k < 0 -> x[-k].toDouble()
                k >= n -> x[2 * (n - 1) - k].toDouble()
                else -> x[k].toDouble()
            }
        }
        pass(d, f, false)
        pass(d, f, true)
        return FloatArray(n) { d[it + pad].toFloat() }
    }
}
