package org.openosc.core.scope

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** 1-2-5 step ladders for the time base and the vertical scale. */
object Ladders {
    private val mantissas = doubleArrayOf(1.0, 2.0, 5.0)

    /** The ladder value nearest to [value]. */
    fun nearest(value: Double): Double {
        if (!(value > 0.0)) return value
        val exp = floor(log10(value)).toInt()
        var best = value
        var bestErr = Double.MAX_VALUE
        for (e in exp - 1..exp + 1) for (m in mantissas) {
            val c = m * 10.0.pow(e)
            val err = abs(log10(c) - log10(value))
            if (err < bestErr) {
                bestErr = err
                best = c
            }
        }
        return clean(best)
    }

    /** One step up (dir > 0) or down (dir < 0) from [value], clamped to [min, max]. */
    fun step(value: Double, dir: Int, min: Double, max: Double): Double {
        var v = nearest(value)
        repeat(abs(dir)) {
            val exp = floor(log10(v) + 1e-9).toInt()
            val base = 10.0.pow(exp)
            val m = Math.round(v / base * 10.0) / 10.0
            v = if (dir > 0) {
                when {
                    m < 1.5 -> 2 * base
                    m < 3.5 -> 5 * base
                    else -> 10 * base
                }
            } else {
                when {
                    m > 3.5 -> 2 * base
                    m > 1.5 -> 1 * base
                    else -> 0.5 * base
                }
            }
        }
        return clean(v.coerceIn(min, max))
    }

    private fun clean(v: Double): Double = String.format(java.util.Locale.ROOT, "%.3g", v).toDouble()

    const val TIME_MIN = 10e-9
    const val TIME_MAX = 20.0
    const val VOLT_MIN = 5e-3
    const val VOLT_MAX = 100.0
}

/** Engineering formatting: 1.25 kHz, 500 µs, 20 mV. */
object Units {
    private val prefixes = listOf(
        1e12 to "T", 1e9 to "G", 1e6 to "M", 1e3 to "k", 1.0 to "", 1e-3 to "m", 1e-6 to "µ", 1e-9 to "n", 1e-12 to "p",
    )

    fun format(value: Double?, unit: String, digits: Int = 3): String {
        if (value == null || value.isNaN() || value.isInfinite()) return "--"
        if (value == 0.0) return "0 $unit"
        val a = abs(value)
        val (scale, prefix) = prefixes.firstOrNull { a >= it.first * 0.9995 } ?: prefixes.last()
        val scaled = value / scale
        val intDigits = floor(log10(abs(scaled))).toInt() + 1
        val decimals = (digits - intDigits).coerceIn(0, 6)
        return String.format(java.util.Locale.ROOT, "%.${decimals}f %s%s", scaled, prefix, unit)
    }

    /**
     * Reads what a person types: "1.5k", "2 MHz", "100m", "4u7", "0,5". The unit letters after
     * the prefix are ignored. Returns null when it is not a number.
     */
    fun parse(text: String): Double? {
        var t = text.trim().replace(',', '.').replace("µ", "u").replace(" ", "")
        if (t.isEmpty()) return null
        // "4k7" style: the prefix as the decimal point.
        Regex("^([0-9]+)([pnumkMG])([0-9]+)$").find(t)?.let { m ->
            t = m.groupValues[1] + "." + m.groupValues[3] + m.groupValues[2]
        }
        val m = Regex("^([-+]?[0-9]*\\.?[0-9]+(?:[eE][-+]?[0-9]+)?)([a-zA-Z%°Ω]*)$").find(t) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        val rest = m.groupValues[2]
        val mult = when {
            rest.isEmpty() -> 1.0
            rest.startsWith("p") -> 1e-12
            rest.startsWith("n") -> 1e-9
            rest.startsWith("u") -> 1e-6
            rest.startsWith("M") -> 1e6
            rest.startsWith("m") -> 1e-3
            rest.startsWith("k") || rest.startsWith("K") -> 1e3
            rest.startsWith("G") -> 1e9
            else -> 1.0
        }
        return v * mult
    }

    /** The next value on a 1-2-5 ladder, up ([dir] > 0) or down. */
    fun step125(value: Double, dir: Int): Double {
        val v = if (value > 0) value else 1.0
        val decade = Math.pow(10.0, floor(log10(v)))
        val mant = v / decade
        val ladder = doubleArrayOf(1.0, 2.0, 5.0, 10.0)
        return if (dir > 0) {
            val next = ladder.firstOrNull { it > mant * 1.0001 } ?: 10.0
            next * decade
        } else {
            val prev = ladder.lastOrNull { it < mant * 0.9999 } ?: 0.5
            prev * decade
        }
    }

    /** SCPI number text without locale surprises. */
    fun scpi(value: Double): String = String.format(java.util.Locale.ROOT, "%.6g", value)
}
