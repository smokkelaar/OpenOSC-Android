package org.openosc.core.analysis

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Which channel carries voltage and which current, and the current probe's ratio. */
data class PowerConfig(
    val voltageChannel: Int = 1,
    val currentChannel: Int = 2,
    /** Amps per volt at the current input (a 100 mV/A clamp is 10). */
    val ampsPerVolt: Double = 1.0,
)

/** Single-phase power from a voltage and a current trace. */
data class PowerReport(
    val vrms: Double,
    val irms: Double,
    /** Real power, W. */
    val real: Double,
    /** Apparent power, VA. */
    val apparent: Double,
    /** Reactive power, var (positive when the current lags: inductive). */
    val reactive: Double,
    val powerFactor: Double,
    /** Phase of the current's fundamental behind the voltage's, degrees. */
    val phaseDeg: Double?,
    val frequency: Double?,
    /** Whole periods used (0 = the whole window, no clear period). */
    val periods: Int,
)

object Power {
    fun analyze(v: FloatArray, iVolts: FloatArray, dt: Double, cfg: PowerConfig): PowerReport? {
        val n = minOf(v.size, iVolts.size)
        if (n < 16 || dt <= 0) return null
        val k = cfg.ampsPerVolt
        // Whole periods between rising zero crossings of the voltage (mean removed).
        var mean = 0.0
        for (j in 0 until n) mean += v[j]
        mean /= n
        val rises = ArrayList<Double>()
        var prev = v[0] - mean
        for (j in 1 until n) {
            val cur = v[j] - mean
            if (prev < 0 && cur >= 0) rises += (j - 1) + (-prev / (cur - prev))
            prev = cur
        }
        var a = 0
        var b = n
        var periods = 0
        var freq: Double? = null
        if (rises.size >= 2) {
            a = Math.ceil(rises.first()).toInt()
            b = Math.floor(rises.last()).toInt().coerceAtMost(n)
            periods = rises.size - 1
            freq = periods / ((rises.last() - rises.first()) * dt)
        }
        if (b - a < 8) {
            a = 0
            b = n
            periods = 0
        }
        var sv = 0.0
        var si = 0.0
        var sp = 0.0
        for (j in a until b) {
            val vv = v[j].toDouble()
            val ii = iVolts[j] * k
            sv += vv * vv
            si += ii * ii
            sp += vv * ii
        }
        val m = (b - a).toDouble()
        val vrms = sqrt(sv / m)
        val irms = sqrt(si / m)
        val p = sp / m
        val s = vrms * irms
        val pf = if (s > 0) (p / s).coerceIn(-1.0, 1.0) else 0.0
        // Phase of the fundamentals (one DFT bin at the measured frequency).
        var phase: Double? = null
        if (freq != null && periods >= 1) {
            val w = 2 * PI * freq * dt
            var vr = 0.0
            var vi = 0.0
            var ir = 0.0
            var ii2 = 0.0
            for (j in a until b) {
                val c = cos(w * j)
                val sn = sin(w * j)
                vr += v[j] * c
                vi -= v[j] * sn
                ir += iVolts[j] * c
                ii2 -= iVolts[j] * sn
            }
            var d = Math.toDegrees(atan2(vi, vr) - atan2(ii2, ir))
            while (d > 180) d -= 360
            while (d < -180) d += 360
            phase = if (k < 0) normalize(d + 180) else d
        }
        val q = sqrt((s * s - p * p).coerceAtLeast(0.0)) * (if ((phase ?: 0.0) < 0) -1 else 1)
        return PowerReport(vrms, irms, p, s, q, pf, phase, freq, periods)
    }

    private fun normalize(d: Double): Double {
        var x = d
        while (x > 180) x -= 360
        while (x < -180) x += 360
        return x
    }
}
