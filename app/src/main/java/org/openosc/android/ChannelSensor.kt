package org.openosc.android

import org.openosc.core.dsp.Measurement
import org.openosc.core.scope.Units
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/** What a channel's volts stand for: a current clamp of 10 mV/A gives 100 A per volt. */
data class ChannelSensor(val perVolt: Double, val unit: String) {
    fun encode() = "$perVolt|${unit.replace('|', '/')}"

    companion object {
        fun decode(text: String?): ChannelSensor? {
            val p = text?.split('|') ?: return null
            val k = p[0].toDoubleOrNull()?.takeIf { it.isFinite() && it != 0.0 } ?: return null
            return ChannelSensor(k, p.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null)
        }
    }
}

/** [volts] of channel [ch] as its sensor's quantity, or as volts without one. */
fun ViewOptions.quantity(ch: Int, volts: Double?, digits: Int = 3): String {
    val s = sensors[ch] ?: return Units.format(volts, "V", digits)
    return Units.reading(volts?.let { it * s.perVolt }, s.unit, digits)
}

/** What RMS values read in: volts, or decibels against [reference] volts. */
enum class LevelUnit(val label: String, val reference: Double) {
    VOLT("Volts", 1.0), DBV("dBV", 1.0), DBU("dBu", sqrt(0.6));

    /** Null for a dead line, which has no level. */
    fun level(volts: Double): Double? = if (volts > 0) 20 * log10(volts / reference) else null
}

/** A measurement of channel [ch] with its unit; levels follow the channel's sensor, times do not. */
fun ViewOptions.measured(ch: Int, m: Measurement, value: Double?, digits: Int = 4): String =
    if (levels != LevelUnit.VOLT && (m == Measurement.RMS || m == Measurement.AC_RMS) && ch in 1..2 && ch !in sensors) {
        value?.let { levels.level(it) }?.let { "${"%.2f".format(Locale.ROOT, it)} ${levels.label}" } ?: "–"
    } else if (m.unit == "V") quantity(ch, value, digits) else Units.format(value, m.unit, digits)
