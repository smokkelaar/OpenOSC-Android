package org.openosc.core.dmm

import org.openosc.core.scope.Units
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Min, max (and when they were), mean and standard deviation of a reading series (Welford). */
class RunningStats {
    var count = 0
        private set
    var min = Double.NaN
        private set
    var max = Double.NaN
        private set
    var mean = 0.0
        private set
    private var m2 = 0.0
    private var minAt = 0L
    private var maxAt = 0L
    private var firstAt = 0L
    private var lastAt = 0L

    val stdDev: Double get() = if (count > 1) sqrt(m2 / (count - 1)) else 0.0

    fun add(v: Double, atMs: Long = 0L) {
        count++
        if (count == 1) firstAt = atMs
        lastAt = atMs
        if (count == 1 || v < min) {
            min = v
            minAt = atMs
        }
        if (count == 1 || v > max) {
            max = v
            maxAt = atMs
        }
        val d = v - mean
        mean += d / count
        m2 += d * (v - mean)
    }

    fun reset() {
        count = 0
        min = Double.NaN
        max = Double.NaN
        mean = 0.0
        m2 = 0.0
    }

    fun snapshot() = StatsSnapshot(count, min, max, mean, stdDev, minAt, maxAt, firstAt, lastAt)
}

data class StatsSnapshot(
    val count: Int,
    val min: Double,
    val max: Double,
    val mean: Double,
    val stdDev: Double,
    val minAtMs: Long = 0,
    val maxAtMs: Long = 0,
    val firstAtMs: Long = 0,
    val lastAtMs: Long = 0,
) {
    val elapsedMs: Long get() = lastAtMs - firstAtMs
}

/**
 * Captures a reading once it has settled, like a meter's AutoHold: probe a test point, the
 * value locks in when it stops moving, and the next capture waits until the probes moved
 * to a clearly different value (or were lifted).
 */
class StableDetector(
    private val window: Int = 4,
    private val relTol: Double = 0.002,
    private val absFloor: Double = 1e-9,
    /** Readings this close to zero count as lifted probes, not as a measurement. */
    private val zeroFloor: Double = absFloor,
) {
    private val recent = ArrayDeque<Double>()
    private var captured: Double? = null
    private var armed = true

    fun reset() {
        recent.clear()
        captured = null
        armed = true
    }

    /** False while it waits for the reading to move away from the last capture. */
    val isArmed: Boolean get() = armed

    /** Treats [v] as just captured: the next capture waits until the reading moves away from it. */
    fun holdAt(v: Double) {
        recent.clear()
        captured = v
        armed = false
    }

    /** Returns the value when it newly settled, otherwise null. A null reading (open, overload) re-arms. */
    fun offer(v: Double?): Double? {
        if (v == null) {
            recent.clear()
            armed = true
            return null
        }
        recent.addLast(v)
        while (recent.size > window) recent.removeFirst()
        val c = captured
        if (!armed && c != null && abs(v - c) > 10 * tol(c)) armed = true
        if (!armed || recent.size < window) return null
        val mean = recent.average()
        val spread = recent.max() - recent.min()
        if (spread > 2 * tol(mean)) return null
        // An almost-zero reading on open probes is not a measurement.
        if (abs(mean) <= zeroFloor) return null
        captured = mean
        armed = false
        return mean
    }

    private fun tol(ref: Double) = max(abs(ref) * relTol, absFloor)
}

/** A kept reading; [unit] is set when it was converted (°C from an RTD, dBu), otherwise it is the function's. */
data class LoggedReading(val atMs: Long, val function: MeterFunction?, val value: Double?, val note: String = "", val unit: String? = null) {
    val unitText: String get() = unit ?: function?.unit ?: ""
}

object MeterCsv {
    private val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)

    fun toCsv(rows: List<LoggedReading>, zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        append("time,epoch_ms,elapsed_s,function,value,unit,note\n")
        val t0 = rows.firstOrNull()?.atMs ?: 0L
        for (r in rows) {
            append(iso.format(Instant.ofEpochMilli(r.atMs).atZone(zone))).append(',')
            append(r.atMs).append(',')
            append(String.format(Locale.ROOT, "%.3f", (r.atMs - t0) / 1000.0)).append(',')
            append(r.function?.label ?: "").append(',')
            append(r.value?.let { String.format(Locale.ROOT, "%.6g", it) } ?: "OL").append(',')
            append(r.unitText.replace(',', ';')).append(',')
            append(r.note.replace(',', ';')).append('\n')
        }
    }
}

/** A short spoken form of a reading: "3.298 volts", "4.70 kilo ohms". */
object Speech {
    fun say(function: MeterFunction?, value: Double?, overload: Boolean): String {
        if (overload || value == null) return "overload"
        val unit = when (function) {
            MeterFunction.VDC, MeterFunction.VAC, MeterFunction.DIODE -> "volts"
            MeterFunction.ADC, MeterFunction.AAC -> "amps"
            MeterFunction.OHM, MeterFunction.CONT -> "ohms"
            MeterFunction.CAP -> "farads"
            MeterFunction.TEMP -> "degrees"
            null -> ""
        }
        if (function == MeterFunction.TEMP) return String.format(Locale.ROOT, "%.1f degrees", value)
        return spoken(value, unit)
    }

    /** Any value with a unit symbol (V, A, Ω, F, Hz, s, %, °C) as words: "8.002 mega hertz". */
    fun number(value: Double, unit: String): String {
        val word = when (unit) {
            "V" -> "volts"
            "A" -> "amps"
            "Ω" -> "ohms"
            "F" -> "farads"
            "Hz" -> "hertz"
            "s" -> "seconds"
            "%" -> return String.format(Locale.ROOT, "%.1f percent", value)
            "°C", "°F" -> return String.format(Locale.ROOT, "%.1f degrees", value)
            "W" -> "watts"
            else -> if (Units.isScaled(unit)) unit else return "${Units.plain(value, "", 4)} $unit".replace("  ", " ")
        }
        return spoken(value, word)
    }

    private fun spoken(value: Double, unit: String): String {
        val a = abs(value)
        val (scale, prefix) = when {
            a == 0.0 -> 1.0 to ""
            a >= 1e6 -> 1e-6 to "mega "
            a >= 1e3 -> 1e-3 to "kilo "
            a >= 1.0 -> 1.0 to ""
            a >= 1e-3 -> 1e3 to "milli "
            a >= 1e-6 -> 1e6 to "micro "
            a >= 1e-9 -> 1e9 to "nano "
            else -> 1e12 to "pico "
        }
        val v = value * scale
        val digits = when {
            abs(v) >= 100 -> "%.1f"
            abs(v) >= 10 -> "%.2f"
            else -> "%.3f"
        }
        val text = String.format(Locale.ROOT, digits, v).trimEnd('0').trimEnd('.')
        return "$text $prefix$unit".trim()
    }
}
