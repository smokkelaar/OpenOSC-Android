package org.openosc.core.gen

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Ready-made shapes for the arbitrary waveform generator, as one period from -1 to 1. */
enum class ArbShape(val label: String) {
    SINE_HARMONICS("Sine + 3rd harmonic"),
    SINC("sin(x)/x"),
    DAMPED("Damped sine"),
    GAUSSIAN("Gaussian pulse"),
    HEARTBEAT("Heartbeat (ECG-like)"),
    STAIRCASE("Staircase (8 steps)"),
    AM("AM, 10 % carrier"),
    EXPONENTIAL("RC charge/discharge"),
    NOISE("Noise"),
    TRAPEZOID("Trapezoid"),
}

object Arb {
    /** Points the generator takes: 2–1024 on the ZT703S DAC, 20–255 on the ZT706S module. */
    fun maxPoints(model: String): Int = if (model.contains("706")) 255 else 1024

    fun minPoints(model: String): Int = if (model.contains("706")) 20 else 2

    fun shape(s: ArbShape, n: Int, seed: Int = 1): FloatArray {
        val r = Random(seed)
        return FloatArray(n) { i ->
            val x = i.toDouble() / n // 0..1 over one period
            val v = when (s) {
                ArbShape.SINE_HARMONICS -> sin(2 * PI * x) + 0.33 * sin(6 * PI * x)
                ArbShape.SINC -> {
                    val u = (x - 0.5) * 8 * PI
                    if (abs(u) < 1e-9) 1.0 else sin(u) / u
                }
                ArbShape.DAMPED -> exp(-5 * x) * sin(2 * PI * 8 * x)
                ArbShape.GAUSSIAN -> exp(-((x - 0.5) * (x - 0.5)) / (2 * 0.05 * 0.05))
                ArbShape.HEARTBEAT -> heartbeat(x)
                ArbShape.STAIRCASE -> floor(x * 8) / 7.0
                ArbShape.AM -> (1 + 0.8 * sin(2 * PI * x)) * sin(2 * PI * 10 * x)
                ArbShape.EXPONENTIAL -> if (x < 0.5) 1 - exp(-x * 10) else exp(-(x - 0.5) * 10)
                ArbShape.NOISE -> r.nextDouble(-1.0, 1.0)
                ArbShape.TRAPEZOID -> when {
                    x < 0.1 -> x / 0.1
                    x < 0.4 -> 1.0
                    x < 0.5 -> 1 - (x - 0.4) / 0.1
                    else -> 0.0
                }
            }
            v.toFloat()
        }
    }

    private fun heartbeat(x: Double): Double {
        fun g(c: Double, w: Double, a: Double) = a * exp(-((x - c) * (x - c)) / (2 * w * w))
        return g(0.18, 0.025, 0.15) + g(0.36, 0.008, -0.12) + g(0.40, 0.010, 1.0) + g(0.44, 0.009, -0.25) + g(0.65, 0.04, 0.3)
    }

    /** Resamples [v] to [n] points (linear), e.g. a captured period into the generator table. */
    fun resample(v: FloatArray, n: Int): FloatArray {
        if (v.isEmpty()) return FloatArray(n)
        if (v.size == 1) return FloatArray(n) { v[0] }
        return FloatArray(n) { i ->
            val x = i.toDouble() * (v.size - 1) / max(1, n - 1)
            val k = floor(x).toInt().coerceAtMost(v.size - 2)
            val f = (x - k).toFloat()
            v[k] + (v[k + 1] - v[k]) * f
        }
    }

    /**
     * One period of a captured trace: from the first rising crossing of its mean, [periodS]
     * long. Falls back to the whole trace when there is no full period in it.
     */
    fun onePeriod(v: FloatArray, dt: Double, periodS: Double?): FloatArray {
        if (periodS == null || periodS <= 0 || dt <= 0) return v
        val len = (periodS / dt).toInt()
        if (len < 4 || len >= v.size) return v
        val mean = v.average().toFloat()
        var start = -1
        for (i in 1 until v.size - len) {
            if (v[i - 1] < mean && v[i] >= mean) {
                start = i
                break
            }
        }
        if (start < 0) return v
        return v.copyOfRange(start, start + len)
    }

    /** Scales values to generator codes so the table spans [low]..[high] (0–4095). */
    fun toCodes(v: FloatArray, low: Int = 0, high: Int = 4095): IntArray {
        if (v.isEmpty()) return IntArray(0)
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (x in v) {
            lo = min(lo, x)
            hi = max(hi, x)
        }
        val span = (hi - lo).takeIf { it > 0 } ?: 1f
        return IntArray(v.size) { i -> (low + (v[i] - lo) / span * (high - low)).toInt().coerceIn(0, 4095) }
    }

    /** SOUR:ARB:DATA payload: little-endian signed 16-bit codes. */
    fun payload(codes: IntArray): ByteArray {
        val b = ByteArray(codes.size * 2)
        for (i in codes.indices) {
            b[2 * i] = (codes[i] and 0xFF).toByte()
            b[2 * i + 1] = (codes[i] shr 8 and 0xFF).toByte()
        }
        return b
    }

    @Suppress("unused")
    private fun rms(v: FloatArray) = sqrt(v.sumOf { (it * it).toDouble() } / v.size)
}
