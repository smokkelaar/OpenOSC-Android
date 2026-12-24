package org.openosc.android

import org.openosc.core.dsp.Measurement
import org.openosc.core.scope.Units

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

/** A measurement of channel [ch] with its unit; levels follow the channel's sensor, times do not. */
fun ViewOptions.measured(ch: Int, m: Measurement, value: Double?, digits: Int = 4): String =
    if (m.unit == "V") quantity(ch, value, digits) else Units.format(value, m.unit, digits)
