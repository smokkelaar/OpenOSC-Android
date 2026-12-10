package org.openosc.core.analysis

import org.openosc.core.dsp.Measurement
import org.openosc.core.dsp.MeasurementSet
import kotlin.math.abs

enum class SignalKind(val label: String) {
    FLAT("DC / flat"),
    SINE("Sine"),
    SQUARE("Square"),
    PULSE("Pulse / PWM"),
    TRIANGLE("Triangle / ramp"),
    SERIAL("Digital data (serial bus?)"),
    NOISE("Noise / irregular"),
    UNKNOWN("Unknown"),
}

/** A plain-language reading of what the trace looks like, with tips. */
data class SignalInsight(val channel: Int, val kind: SignalKind, val details: List<String>)

object Insights {
    /**
     * Heuristics on the sample histogram, the edge statistics and (when available) the
     * harmonic content. Meant as a quick hint, not a verdict.
     */
    fun classify(t: DisplayTrace, m: MeasurementSet?, h: HarmonicReport?): SignalInsight {
        val v = t.samples()
        val details = ArrayList<String>()
        if (v.size < 16) return SignalInsight(t.channel, SignalKind.UNKNOWN, details)
        var lo = v[0]
        var hi = v[0]
        for (x in v) {
            if (x < lo) lo = x
            if (x > hi) hi = x
        }
        val span = hi - lo
        val mean = v.average()
        if (span < 0.02 * (abs(mean) + 0.05)) {
            details += "Steady level of %.4g V".format(mean)
            return SignalInsight(t.channel, SignalKind.FLAT, details)
        }
        // Histogram in 20 bins: two-level signals pile up at both ends.
        val bins = IntArray(20)
        for (x in v) bins[((x - lo) / span * 19.999f).toInt().coerceIn(0, 19)]++
        val n = v.size.toDouble()
        val ends = (bins[0] + bins[1] + bins[18] + bins[19]) / n
        val middle = bins.slice(5..14).sum() / n
        val flatness = bins.slice(2..17).let { s -> (s.maxOrNull() ?: 0).toDouble() / ((s.minOrNull() ?: 0) + 1) }
        val freq = m?.get(Measurement.FREQ)
        val duty = m?.get(Measurement.DUTY)
        val cycles = m?.get(Measurement.CYCLES) ?: 0.0
        val kind = when {
            ends > 0.85 -> {
                val baud = Decoding.estimateBaud(v, t.dt, lo + span / 2)
                val posW = m?.get(Measurement.POS_WIDTH)
                val period = m?.get(Measurement.PERIOD)
                val irregular = baud != null && period != null && posW != null && cycles >= 3 &&
                    1.0 / baud < 0.6 * minOf(posW, period - posW)
                when {
                    irregular -> {
                        details += "Pulse widths vary: looks like serial data near %.0f baud. Try the UART decoder.".format(baud)
                        SignalKind.SERIAL
                    }
                    duty != null && abs(duty - 50) < 5 -> SignalKind.SQUARE
                    else -> SignalKind.PULSE
                }
            }
            h != null && h.thdPercent < 3.0 && middle > 0.25 -> SignalKind.SINE
            flatness < 1.8 && middle > 0.4 -> SignalKind.TRIANGLE
            h == null && middle in 0.25..0.55 && cycles >= 2 -> SignalKind.SINE
            cycles < 1 -> SignalKind.NOISE
            else -> SignalKind.UNKNOWN
        }
        if (freq != null) details += "Frequency %s".format(org.openosc.core.scope.Units.format(freq, "Hz"))
        if (duty != null && (kind == SignalKind.PULSE || kind == SignalKind.SQUARE)) details += "Duty cycle %.1f %%".format(duty)
        if (h != null) {
            details += "THD %.2f %% (%.1f dB), SINAD %.1f dB".format(h.thdPercent, h.thdDb, h.sinadDb)
            if (kind == SignalKind.SINE && h.thdPercent > 1.0) details += "Visible distortion: check for clipping or a loaded output"
        }
        m?.get(Measurement.OVERSHOOT)?.let { if (it > 10 && (kind == SignalKind.SQUARE || kind == SignalKind.PULSE)) details += "Overshoot %.0f %%: ringing, check probe compensation and ground lead".format(it) }
        return SignalInsight(t.channel, kind, details)
    }
}
