package org.openosc.core.dmm

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ---------------------------------------------------------------------- long trend

/** One column of a long trend: every reading of a stretch of time, as its extremes and mean. */
data class TrendColumn(val atMs: Long, val endMs: Long, val min: Double, val max: Double, val mean: Double, val count: Int)

/**
 * A trend of any length in a fixed amount of memory. When it is full, neighbours merge and each
 * column covers twice the time; the extremes stay, so a short spike stays visible for days.
 */
class LongTrend(private val capacity: Int = 1200, private val startMs: Long = 250) {
    private val columns = ArrayList<TrendColumn>()
    private var stepMs = startMs

    /** Time per column now. */
    val columnMs: Long get() = stepMs

    fun reset() {
        columns.clear()
        stepMs = startMs
    }

    fun add(atMs: Long, v: Double) {
        val last = columns.lastOrNull()
        if (last != null && atMs - last.atMs < stepMs) {
            columns[columns.size - 1] = merge(last, TrendColumn(atMs, atMs, v, v, v, 1))
            return
        }
        if (columns.size >= capacity) halve()
        columns += TrendColumn(atMs, atMs, v, v, v, 1)
    }

    fun snapshot(): List<TrendColumn> = ArrayList(columns)

    private fun halve() {
        while (columns.size >= capacity) {
            stepMs *= 2
            val out = ArrayList<TrendColumn>(capacity)
            for (c in columns) {
                val l = out.lastOrNull()
                if (l != null && c.atMs - l.atMs < stepMs) out[out.size - 1] = merge(l, c) else out += c
            }
            columns.clear()
            columns += out
        }
    }

    private fun merge(a: TrendColumn, b: TrendColumn): TrendColumn {
        val n = a.count + b.count
        return TrendColumn(a.atMs, b.endMs, min(a.min, b.min), max(a.max, b.max), (a.mean * a.count + b.mean * b.count) / n, n)
    }
}

// ---------------------------------------------------------------------- events

/** One time the reading was past the limit. [endMs] is null while it lasts. */
data class MeterEvent(val startMs: Long, val endMs: Long?, val peak: Double)

data class EventState(
    val active: Boolean = false,
    val count: Int = 0,
    val totalMs: Long = 0,
    val events: List<MeterEvent> = emptyList(),
    val sinceMs: Long? = null,
)

/**
 * A stopwatch and counter worked by the reading: how often, when and how long it was above (or
 * below) a limit. How long a pump runs, how often a relay drops out, when a supply dipped.
 * The reading has to come back by [hysteresis] to end an event, so noise at the limit counts once.
 */
class EventTimer(val limit: Double, val above: Boolean, val hysteresis: Double = abs(limit) * 0.02) {
    var state = EventState()
        private set
    private var lastAt: Long? = null

    /** Feeds one reading; a null [value] is overload, which is above every limit. */
    fun add(atMs: Long, value: Double?): EventState {
        val s = state
        val v = value ?: Double.POSITIVE_INFINITY
        val inside = when {
            above -> if (s.active) v > limit - hysteresis else v > limit
            else -> if (s.active) v < limit + hysteresis else v < limit
        }
        val step = lastAt?.let { (atMs - it).coerceAtLeast(0) } ?: 0
        lastAt = atMs
        val since = s.sinceMs ?: atMs
        state = when {
            inside && !s.active -> s.copy(active = true, count = s.count + 1, events = (s.events + MeterEvent(atMs, null, v)).takeLast(MAX_EVENTS), sinceMs = since)
            inside -> {
                val e = s.events.last()
                s.copy(totalMs = s.totalMs + step, events = s.events.dropLast(1) + e.copy(peak = if (above) max(e.peak, v) else min(e.peak, v)))
            }
            s.active -> s.copy(active = false, totalMs = s.totalMs + step, events = s.events.dropLast(1) + s.events.last().copy(endMs = atMs))
            else -> s.copy(sinceMs = since)
        }
        return state
    }

    private companion object {
        const val MAX_EVENTS = 500
    }
}

// ---------------------------------------------------------------------- process capability

/**
 * How well a batch of parts fits its limits. Cp compares the spread with the width of the limits,
 * Cpk also counts how far the mean is off centre; 1.33 is the usual target.
 */
data class Capability(val count: Int, val mean: Double, val stdDev: Double, val cp: Double, val cpk: Double) {
    val verdict: String
        get() = when {
            cpk >= 1.33 -> "Capable"
            cpk >= 1.0 -> "Marginal"
            else -> "Not capable"
        }

    companion object {
        fun of(values: List<Double>, low: Double, high: Double): Capability? {
            if (values.size < 5 || high <= low) return null
            val mean = values.average()
            val sd = sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
            if (sd <= 0) return null
            return Capability(values.size, mean, sd, (high - low) / (6 * sd), min(high - mean, mean - low) / (3 * sd))
        }
    }
}
