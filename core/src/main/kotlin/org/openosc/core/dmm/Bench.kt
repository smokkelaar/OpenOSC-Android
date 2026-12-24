package org.openosc.core.dmm

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

// ---------------------------------------------------------------------- E series

enum class ESeries(val label: String, val tolerancePct: Double, val values: DoubleArray) {
    E6("E6 (20 %)", 20.0, doubleArrayOf(1.0, 1.5, 2.2, 3.3, 4.7, 6.8)),
    E12("E12 (10 %)", 10.0, doubleArrayOf(1.0, 1.2, 1.5, 1.8, 2.2, 2.7, 3.3, 3.9, 4.7, 5.6, 6.8, 8.2)),
    E24("E24 (5 %)", 5.0, doubleArrayOf(
        1.0, 1.1, 1.2, 1.3, 1.5, 1.6, 1.8, 2.0, 2.2, 2.4, 2.7, 3.0,
        3.3, 3.6, 3.9, 4.3, 4.7, 5.1, 5.6, 6.2, 6.8, 7.5, 8.2, 9.1,
    )),
    E96("E96 (1 %)", 1.0, doubleArrayOf(
        1.00, 1.02, 1.05, 1.07, 1.10, 1.13, 1.15, 1.18, 1.21, 1.24, 1.27, 1.30, 1.33, 1.37, 1.40, 1.43,
        1.47, 1.50, 1.54, 1.58, 1.62, 1.65, 1.69, 1.74, 1.78, 1.82, 1.87, 1.91, 1.96, 2.00, 2.05, 2.10,
        2.15, 2.21, 2.26, 2.32, 2.37, 2.43, 2.49, 2.55, 2.61, 2.67, 2.74, 2.80, 2.87, 2.94, 3.01, 3.09,
        3.16, 3.24, 3.32, 3.40, 3.48, 3.57, 3.65, 3.74, 3.83, 3.92, 4.02, 4.12, 4.22, 4.32, 4.42, 4.53,
        4.64, 4.75, 4.87, 4.99, 5.11, 5.23, 5.36, 5.49, 5.62, 5.76, 5.90, 6.04, 6.19, 6.34, 6.49, 6.65,
        6.81, 6.98, 7.15, 7.32, 7.50, 7.68, 7.87, 8.06, 8.25, 8.45, 8.66, 8.87, 9.09, 9.31, 9.53, 9.76,
    )),
    ;

    /** The nearest standard value (on a log scale) and the measured deviation from it, %. */
    fun nearest(value: Double): Pair<Double, Double>? {
        if (value <= 0 || value.isNaN() || value.isInfinite()) return null
        val decade = 10.0.pow(floor(log10(value)))
        val candidates = values.map { it * decade } + (values.first() * decade * 10)
        val best = candidates.minBy { abs(log10(value / it)) }
        return best to (value / best - 1) * 100
    }
}

// ---------------------------------------------------------------------- resistor colours

enum class BandColor(val label: String, val digit: Int?, val argb: Long) {
    SILVER("silver", null, 0xFFC0C0C0), GOLD("gold", null, 0xFFD4AF37),
    BLACK("black", 0, 0xFF000000), BROWN("brown", 1, 0xFF8B4513), RED("red", 2, 0xFFE53935),
    ORANGE("orange", 3, 0xFFFB8C00), YELLOW("yellow", 4, 0xFFFDD835), GREEN("green", 5, 0xFF43A047),
    BLUE("blue", 6, 0xFF1E88E5), VIOLET("violet", 7, 0xFF8E24AA), GREY("grey", 8, 0xFF9E9E9E), WHITE("white", 9, 0xFFFFFFFF),
}

object ResistorCode {
    private val digits = BandColor.entries.filter { it.digit != null }

    /**
     * Colour bands for [ohms]: 2 significant digits (4-band, with a gold 5 % band) or 3 digits
     * (5-band, brown 1 %). Null when the value does not fit the code (below 0.1 Ω or above 99 GΩ).
     */
    fun bands(ohms: Double, significant: Int = 2): List<BandColor>? {
        if (ohms < 0.1 || ohms >= 1e11) return null
        var exp = floor(log10(ohms)).toInt() - (significant - 1)
        var mant = (ohms / 10.0.pow(exp)).roundToInt()
        if (mant >= 10.0.pow(significant)) {
            mant /= 10
            exp += 1
        }
        val ds = mant.toString().padStart(significant, '0').map { c -> digits.first { it.digit == c - '0' } }
        val mult = when (exp) {
            -2 -> BandColor.SILVER
            -1 -> BandColor.GOLD
            in 0..9 -> digits.first { it.digit == exp }
            else -> return null
        }
        return ds + mult + if (significant == 2) BandColor.GOLD else BandColor.BROWN
    }
}

// ---------------------------------------------------------------------- tolerance sorting

enum class SortResult(val label: String) { PASS("PASS"), LOW("LOW"), HIGH("HIGH") }

/** Sorting parts against a nominal value: in tolerance, low or high, with the deviation. */
data class ToleranceCheck(val nominal: Double, val tolerancePct: Double) {
    val low: Double get() = nominal - abs(nominal) * tolerancePct / 100
    val high: Double get() = nominal + abs(nominal) * tolerancePct / 100

    fun deviationPct(value: Double): Double = (value / nominal - 1) * 100

    fun judge(value: Double): SortResult {
        val d = deviationPct(value)
        return when {
            d < -tolerancePct -> SortResult.LOW
            d > tolerancePct -> SortResult.HIGH
            else -> SortResult.PASS
        }
    }
}

// ---------------------------------------------------------------------- battery test

data class DischargeState(
    val elapsedS: Double = 0.0,
    val mAh: Double = 0.0,
    val mWh: Double = 0.0,
    val startVolts: Double? = null,
    val volts: Double? = null,
    val amps: Double? = null,
    val done: Boolean = false,
    val samples: Int = 0,
)

/**
 * A battery capacity test with the meter: either the battery voltage across a known load
 * resistor (current = V / R), or the current itself with an entered nominal voltage for the
 * energy. Integrates with the trapezoid rule and stops after three readings below the cut-off.
 */
class DischargeTest(
    private val loadOhms: Double?,
    private val cutoffVolts: Double?,
    private val nominalVolts: Double? = null,
) {
    var state = DischargeState()
        private set
    private var lastAt: Long? = null
    private var lastA = 0.0
    private var lastW = 0.0
    private var below = 0

    fun reset() {
        state = DischargeState()
        lastAt = null
        below = 0
    }

    /** Feeds one reading; [function] says whether [value] is volts or amps. */
    fun add(atMs: Long, function: MeterFunction?, value: Double?): DischargeState {
        if (state.done || value == null) return state
        val (volts, amps) = when (function) {
            MeterFunction.VDC -> {
                val r = loadOhms ?: return state
                value to value / r
            }
            MeterFunction.ADC -> (nominalVolts) to abs(value)
            else -> return state
        }
        val watts = (volts ?: 0.0) * amps
        val prev = lastAt
        var s = state
        if (prev != null && atMs > prev) {
            val dtH = (atMs - prev) / 3_600_000.0
            s = s.copy(
                elapsedS = s.elapsedS + (atMs - prev) / 1000.0,
                mAh = s.mAh + (lastA + amps) / 2 * dtH * 1000,
                mWh = s.mWh + (lastW + watts) / 2 * dtH * 1000,
            )
        }
        lastAt = atMs
        lastA = amps
        lastW = watts
        val cut = cutoffVolts
        if (function == MeterFunction.VDC && cut != null && volts != null && volts <= cut) below++ else below = 0
        s = s.copy(
            startVolts = s.startVolts ?: volts,
            volts = volts,
            amps = amps,
            done = below >= 3,
            samples = s.samples + 1,
        )
        state = s
        return s
    }
}
