package org.openosc.core.analysis

import kotlin.math.abs
import kotlin.math.floor

/** A golden waveform for one channel: volts at t0 + i*dt. */
class MaskReference(val channel: Int, val t0: Double, val dt: Double, val v: FloatArray) {
    /** The reference at time [t], linearly interpolated; null outside it. */
    fun at(t: Double): Float? {
        val x = (t - t0) / dt
        if (x < 0 || x > v.size - 1) return null
        val i = floor(x).toInt().coerceAtMost(v.size - 2)
        val f = (x - i).toFloat()
        return v[i] + (v[i + 1] - v[i]) * f
    }
}

data class MaskResult(
    val pass: Boolean,
    /** Samples outside the band, all channels together. */
    val outside: Int,
    val checked: Int,
    /** Largest distance from the reference, in divisions. */
    val worstDiv: Double,
    /** Time of the worst point, seconds from the trigger. */
    val worstAt: Double?,
    val failedChannels: Set<Int>,
)

/**
 * Pass/fail against a golden waveform: every frame is compared with the reference within a
 * band of ± [toleranceDiv] divisions; a frame fails when more than [allowedOutside] samples
 * leave the band. Peak (min/max) data is checked on both edges of each bucket.
 */
object MaskTest {
    fun check(
        traces: Map<Int, DisplayTrace>,
        refs: List<MaskReference>,
        voltsPerDiv: (Int) -> Double,
        toleranceDiv: Double,
        allowedOutside: Int = 0,
    ): MaskResult? {
        var outside = 0
        var checked = 0
        var worst = 0.0
        var worstAt: Double? = null
        val failed = HashSet<Int>()
        for (ref in refs) {
            val t = traces[ref.channel] ?: continue
            val vpd = voltsPerDiv(ref.channel).takeIf { it > 0 } ?: continue
            val tol = toleranceDiv * vpd
            for (i in 0 until t.count) {
                val time = t.t0 + i * t.dt
                val r = ref.at(time) ?: continue
                checked++
                val lo = t.min[i]
                val hi = t.max?.get(i) ?: lo
                val dev = maxOf(abs(hi - r), abs(lo - r)).toDouble()
                if (dev > worst) {
                    worst = dev
                    worstAt = time
                }
                if (dev > tol) {
                    outside++
                    failed += ref.channel
                }
            }
        }
        if (checked == 0) return null
        val worstDiv = worst / (refs.firstOrNull { it.channel in failed }?.let { voltsPerDiv(it.channel) } ?: voltsPerDiv(refs.first().channel)).coerceAtLeast(1e-12)
        return MaskResult(outside <= allowedOutside, outside, checked, worstDiv, worstAt, failed)
    }
}
