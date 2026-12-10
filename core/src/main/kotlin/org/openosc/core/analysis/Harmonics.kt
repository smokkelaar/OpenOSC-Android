package org.openosc.core.analysis

import org.openosc.core.dsp.Spectrum
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Harmonic content derived from a dBV spectrum. */
data class HarmonicReport(
    val fundamentalHz: Double,
    val fundamentalDbv: Double,
    /** dBc of harmonics 2..N (null when beyond Nyquist). */
    val harmonicsDbc: List<Double?>,
    val thdPercent: Double,
    val thdDb: Double,
    /** Signal to noise and distortion, dB. */
    val sinadDb: Double,
)

object Harmonics {
    /** Sums the power in a few bins around each harmonic so window leakage is included. */
    fun analyze(s: Spectrum, maxHarmonic: Int = 10): HarmonicReport? {
        if (s.bins < 16 || s.peakHz <= 0 || s.binHz <= 0) return null
        val p = DoubleArray(s.bins) { 10.0.pow(s.dbv[it] / 10.0) } // V^2 RMS per bin
        // The bands around neighbouring harmonics must not overlap, or the fundamental's skirt
        // counts as distortion: with fewer than 8 bins per harmonic there is no honest THD.
        val binsPerHarmonic = s.peakHz / s.binHz
        if (binsPerHarmonic < 8) return null
        val half = minOf(3, (binsPerHarmonic / 2 - 2).toInt())
        fun bandPower(hz: Double): Double? {
            val c = (hz / s.binHz).roundToInt()
            if (c - half < 1 || c + half >= s.bins) return null
            var sum = 0.0
            for (k in c - half..c + half) sum += p[k]
            return sum
        }
        val fund = bandPower(s.peakHz) ?: return null
        if (fund <= 0) return null
        val dbc = ArrayList<Double?>()
        var harmSum = 0.0
        for (h in 2..maxHarmonic) {
            val hp = bandPower(s.peakHz * h)
            dbc += hp?.let { 10 * log10(it / fund) }
            if (hp != null) harmSum += hp
        }
        var total = 0.0
        for (k in 2 until s.bins) total += p[k] // skip DC and the first bin
        val noiseAndDist = (total - fund).coerceAtLeast(1e-30)
        val thd = sqrt(harmSum / fund)
        return HarmonicReport(
            fundamentalHz = s.peakHz,
            fundamentalDbv = 10 * log10(fund),
            harmonicsDbc = dbc,
            thdPercent = 100 * thd,
            thdDb = 20 * log10(thd.coerceAtLeast(1e-12)),
            sinadDb = 10 * log10(fund / noiseAndDist),
        )
    }
}
