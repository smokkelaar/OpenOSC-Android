package org.openosc.core.dmm

import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sqrt

/** What the phone makes of a reading, besides showing it as it is. */
enum class ConversionKind(val label: String, val functions: Set<MeterFunction>, val hint: String) {
    NONE("As measured", MeterFunction.entries.toSet(), ""),
    RTD("Pt RTD", setOf(MeterFunction.OHM), "A platinum temperature sensor on Ω. The lead resistance (short the leads at the sensor to measure it) is taken off."),
    NTC("NTC", setOf(MeterFunction.OHM), "An NTC thermistor on Ω, from its resistance at 25 °C and its beta value."),
    LOOP("Current loop", setOf(MeterFunction.ADC), "A transmitter's 4–20 mA or 0–20 mA signal in its own unit. The meter goes in series with the loop."),
    LEVEL("Level in dB", setOf(MeterFunction.VAC, MeterFunction.VDC), "The voltage as a level: dBV, dBu, or dBm in a load."),
    LINEAR("Scale", MeterFunction.entries.toSet() - MeterFunction.CONT, "Reading × factor + offset: a current clamp (10 mV/A is × 100, unit A), a shunt, a divider or any sensor."),
    CORRECT("Probe correction", setOf(MeterFunction.TEMP), "Corrects a thermocouple with one or two known points, such as ice water and boiling water."),
}

enum class LevelReference(val label: String, val unit: String) {
    DBV("dBV (1 V)", "dBV"),
    DBU("dBu (0.775 V)", "dBu"),
    DBM("dBm (1 mW)", "dBm"),
}

/** Settings of a conversion. One flat record, so it is simple to keep and to edit. */
data class Conversion(
    val kind: ConversionKind = ConversionKind.NONE,
    /** RTD: resistance at 0 °C. */
    val rtdOhms: Double = 100.0,
    val leadOhms: Double = 0.0,
    /** NTC: resistance at 25 °C and beta. */
    val ntcOhms: Double = 10_000.0,
    val ntcBeta: Double = 3950.0,
    /** Loop: the values at the low end and at 20 mA. */
    val loopLow: Double = 0.0,
    val loopHigh: Double = 100.0,
    val loopUnit: String = "%",
    val loopFromZero: Boolean = false,
    val loopSquareRoot: Boolean = false,
    /** Loop: name the NAMUR NE43 fault bands. */
    val loopNamur: Boolean = true,
    val level: LevelReference = LevelReference.DBU,
    /** The load for dBm. */
    val levelOhms: Double = 600.0,
    val factor: Double = 1.0,
    val offset: Double = 0.0,
    val unit: String = "",
    /** Correction: what the probe read at the true temperatures. The second point is optional. */
    val read1: Double = 0.0,
    val true1: Double = 0.0,
    val read2: Double? = null,
    val true2: Double? = null,
) {
    fun appliesTo(f: MeterFunction?): Boolean = kind != ConversionKind.NONE && f != null && f in kind.functions

    /** The converted reading; a null value has no meaning in this unit, and [Converted.tag] says why. */
    fun convert(f: MeterFunction, v: Double): Converted = when (kind) {
        ConversionKind.NONE -> Converted(v, f.unit)
        ConversionKind.RTD -> {
            val t = Rtd.celsius(v - leadOhms, rtdOhms)
            Converted(t, "°C", if (t == null) "OUT OF RANGE" else null)
        }
        ConversionKind.NTC -> {
            val t = ntcCelsius(v)
            Converted(t, "°C", if (t == null) "OUT OF RANGE" else null)
        }
        ConversionKind.LOOP -> loop(v * 1000)
        ConversionKind.LEVEL -> {
            val ref = when (level) {
                LevelReference.DBV -> 1.0
                LevelReference.DBU -> sqrt(0.6)
                LevelReference.DBM -> sqrt(1e-3 * levelOhms)
            }
            val a = abs(v)
            Converted(if (a > 0 && ref > 0) 20 * log10(a / ref) else null, level.unit, if (a > 0) null else "NO SIGNAL")
        }
        ConversionKind.LINEAR -> Converted(v * factor + offset, unit.ifBlank { f.unit })
        ConversionKind.CORRECT -> Converted(correct(v), "°C")
    }

    private fun ntcCelsius(ohms: Double): Double? {
        if (ohms <= 0 || ntcOhms <= 0 || ntcBeta <= 0) return null
        val inv = 1 / 298.15 + ln(ohms / ntcOhms) / ntcBeta
        if (inv <= 0) return null
        return (1 / inv - 273.15).takeIf { it in -100.0..400.0 }
    }

    /** Resistance of the NTC at [celsius], for checks. */
    fun ntcResistance(celsius: Double): Double = ntcOhms * exp(ntcBeta * (1 / (celsius + 273.15) - 1 / 298.15))

    private fun loop(mA: Double): Converted {
        val low = if (loopFromZero) 0.0 else 4.0
        if (!loopFromZero && abs(mA) < 1.0) return Converted(null, loopUnit, "LOOP OPEN")
        var x = (mA - low) / (20.0 - low)
        val tag = when {
            !loopFromZero && loopNamur && mA in 1.0..3.6 -> "FAULT LOW"
            !loopFromZero && loopNamur && mA >= 21.0 -> "FAULT HIGH"
            mA < low -> "LOW"
            mA > 20.0 -> "HIGH"
            else -> null
        }
        if (loopSquareRoot) x = sqrt(x.coerceIn(0.0, 1.0))
        return Converted(loopLow + x * (loopHigh - loopLow), loopUnit, tag)
    }

    private fun correct(v: Double): Double {
        val r2 = read2
        val t2 = true2
        if (r2 == null || t2 == null || abs(r2 - read1) < 1e-6) return v + (true1 - read1)
        return true1 + (v - read1) * (t2 - true1) / (r2 - read1)
    }

    /** One line that says what is set, for the tag above the reading. */
    val summary: String
        get() = when (kind) {
            ConversionKind.NONE -> ""
            ConversionKind.RTD -> "Pt${plain(rtdOhms)}"
            ConversionKind.NTC -> "NTC ${Units.format(ntcOhms, "Ω")}"
            ConversionKind.LOOP -> if (loopFromZero) "0–20 mA" else "4–20 mA"
            ConversionKind.LEVEL -> if (level == LevelReference.DBM) "dBm in ${plain(levelOhms)} Ω" else level.unit
            ConversionKind.LINEAR -> "× ${plain(factor)}" + if (offset != 0.0) " ${if (offset > 0) "+" else "−"} ${plain(abs(offset))}" else ""
            ConversionKind.CORRECT -> "Corrected"
        }

    fun encode(): String = listOf(
        kind.name, rtdOhms, leadOhms, ntcOhms, ntcBeta, loopLow, loopHigh, loopUnit.clean(), loopFromZero, loopSquareRoot, loopNamur,
        level.name, levelOhms, factor, offset, unit.clean(), read1, true1, read2 ?: "", true2 ?: "",
    ).joinToString("|")

    companion object {
        private fun String.clean() = replace('|', '/').replace('\n', ' ')

        private fun plain(v: Double): String = java.math.BigDecimal(v).round(java.math.MathContext(5)).stripTrailingZeros().toPlainString()

        /** Reads [encode]'s text; anything it can't use falls back to the default. */
        fun decode(text: String?): Conversion {
            val p = text?.split('|') ?: return Conversion()
            val d = Conversion()
            fun num(i: Int, def: Double) = p.getOrNull(i)?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: def
            fun bool(i: Int, def: Boolean) = p.getOrNull(i)?.toBooleanStrictOrNull() ?: def
            return Conversion(
                kind = ConversionKind.entries.firstOrNull { it.name == p[0] } ?: ConversionKind.NONE,
                rtdOhms = num(1, d.rtdOhms), leadOhms = num(2, d.leadOhms),
                ntcOhms = num(3, d.ntcOhms), ntcBeta = num(4, d.ntcBeta),
                loopLow = num(5, d.loopLow), loopHigh = num(6, d.loopHigh), loopUnit = p.getOrNull(7) ?: d.loopUnit,
                loopFromZero = bool(8, d.loopFromZero), loopSquareRoot = bool(9, d.loopSquareRoot), loopNamur = bool(10, d.loopNamur),
                level = LevelReference.entries.firstOrNull { it.name == p.getOrNull(11) } ?: d.level, levelOhms = num(12, d.levelOhms),
                factor = num(13, d.factor), offset = num(14, d.offset), unit = p.getOrNull(15) ?: d.unit,
                read1 = num(16, d.read1), true1 = num(17, d.true1),
                read2 = p.getOrNull(18)?.toDoubleOrNull(), true2 = p.getOrNull(19)?.toDoubleOrNull(),
            )
        }
    }
}

data class Converted(val value: Double?, val unit: String, val tag: String? = null)

/** Platinum resistance thermometers after IEC 60751 (Callendar–Van Dusen). */
object Rtd {
    private const val A = 3.9083e-3
    private const val B = -5.775e-7
    private const val C = -4.183e-12

    fun ohms(celsius: Double, r0: Double): Double {
        val t = celsius
        return r0 * (1 + A * t + B * t * t + if (t < 0) C * (t - 100) * t * t * t else 0.0)
    }

    /** Temperature for [ohms], or null outside -200..850 °C. */
    fun celsius(ohms: Double, r0: Double): Double? {
        if (r0 <= 0) return null
        if (ohms < ohms(-200.0, r0) || ohms > ohms(850.0, r0)) return null
        val r = ohms / r0
        // Exact at and above 0 °C; below, the starting point for Newton's method.
        var t = (-A + sqrt(A * A - 4 * B * (1 - r))) / (2 * B)
        if (r < 1) {
            repeat(6) {
                val slope = A + 2 * B * t + C * (4 * t * t * t - 300 * t * t)
                t -= (ohms(t, 1.0) - r) / slope
            }
        }
        return t
    }
}

fun celsiusToFahrenheit(c: Double): Double = c * 9 / 5 + 32
