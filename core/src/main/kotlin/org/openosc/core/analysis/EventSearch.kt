package org.openosc.core.analysis

/**
 * Search a captured record for events, like the search and navigate of bench scopes: every
 * edge, every pulse wider or narrower than a limit, runt pulses that cross a low threshold
 * but not a high one, and gaps without an edge. On a stopped record of up to 64K points the
 * phone lists them all, with the width statistics, and the plot jumps from one to the next.
 */
object EventSearch {
    enum class Kind(val label: String) {
        RISING("Rising edges"),
        FALLING("Falling edges"),
        POSITIVE("Positive pulses"),
        NEGATIVE("Negative pulses"),
        RUNT("Runt pulses"),
        GAP("Gaps (no edge)"),
    }

    enum class Condition(val label: String) { ANY("any"), WIDER("wider than"), NARROWER("narrower than") }

    /** One match: [t] is where it starts (seconds, the record's time), [width] its length. */
    data class Event(val t: Double, val width: Double?, val peak: Double? = null)

    data class Result(val events: List<Event>, val total: Int, val level: Double, val low: Double, val high: Double) {
        val widths: List<Double> get() = events.mapNotNull { it.width }
    }

    const val MAX_EVENTS = 2000

    /** The levels a search uses when none are given: the middle and 25 / 75 % of the trace's span. */
    fun levels(v: FloatArray): Triple<Double, Double, Double> {
        val s = v.copyOf().also { it.sort() }
        val lo = s[(s.size * 0.01).toInt().coerceIn(0, s.size - 1)].toDouble()
        val hi = s[(s.size * 0.99).toInt().coerceIn(0, s.size - 1)].toDouble()
        return Triple((lo + hi) / 2, lo + 0.25 * (hi - lo), lo + 0.75 * (hi - lo))
    }

    private fun cross(v: FloatArray, i: Int, level: Double): Double {
        val a = v[i - 1]
        val b = v[i]
        return if (a == b) i.toDouble() else i - 1 + ((level - a) / (b - a)).coerceIn(0.0, 1.0)
    }

    /**
     * Searches [v] (sample 0 at [t0], one every [dt]). Edges and pulses use [level] with a
     * hysteresis of [hysteresis] volts; runts use [low] and [high]. [limit] applies to the
     * width with [condition].
     */
    fun search(
        v: FloatArray?,
        t0: Double,
        dt: Double,
        kind: Kind,
        level: Double? = null,
        low: Double? = null,
        high: Double? = null,
        condition: Condition = Condition.ANY,
        limit: Double? = null,
        hysteresis: Double? = null,
    ): Result? {
        if (v == null || v.size < 4 || dt <= 0) return null
        val (lm, ll, lh) = levels(v)
        val lev = level ?: lm
        val lo = low ?: ll
        val hi = high ?: lh
        val hy = hysteresis ?: (0.05 * (lh - ll) * 2)
        fun accept(w: Double?): Boolean = when {
            w == null || limit == null || condition == Condition.ANY -> true
            condition == Condition.WIDER -> w > limit
            else -> w < limit
        }
        val out = ArrayList<Event>()
        var total = 0
        fun add(e: Event) {
            if (!accept(e.width)) return
            total++
            if (out.size < MAX_EVENTS) out += e
        }
        // Edges with hysteresis: a rising edge counts once the signal was below lev − hy.
        var state = if (v[0] > lev) 1 else -1
        var lastRise = -1.0
        var lastFall = -1.0
        var lastEdge = -1.0
        when (kind) {
            Kind.RUNT -> {
                // A pulse that rises through low and falls back below it without reaching high.
                var startAt = -1.0
                var peak = Double.NEGATIVE_INFINITY
                var full = false
                for (i in 1 until v.size) {
                    if (v[i - 1] < lo && v[i] >= lo) {
                        startAt = cross(v, i, lo)
                        peak = v[i].toDouble()
                        full = false
                    }
                    if (startAt >= 0) {
                        peak = maxOf(peak, v[i].toDouble())
                        if (v[i] >= hi) full = true
                        if (v[i - 1] >= lo && v[i] < lo) {
                            if (!full) add(Event(t0 + startAt * dt, (cross(v, i, lo) - startAt) * dt, peak))
                            startAt = -1.0
                        }
                    }
                }
            }
            else -> for (i in 1 until v.size) {
                if (state < 0 && v[i] > lev + hy) {
                    // Rising through the level: find the crossing between here and the last low sample.
                    var k = i
                    while (k > 1 && v[k - 1] > lev) k--
                    val t = cross(v, k, lev)
                    state = 1
                    when (kind) {
                        Kind.RISING -> add(Event(t0 + t * dt, if (lastRise >= 0) (t - lastRise) * dt else null))
                        Kind.NEGATIVE -> if (lastFall >= 0) add(Event(t0 + lastFall * dt, (t - lastFall) * dt))
                        Kind.GAP -> if (lastEdge >= 0) add(Event(t0 + lastEdge * dt, (t - lastEdge) * dt))
                        else -> {}
                    }
                    lastRise = t
                    lastEdge = t
                } else if (state > 0 && v[i] < lev - hy) {
                    var k = i
                    while (k > 1 && v[k - 1] < lev) k--
                    val t = cross(v, k, lev)
                    state = -1
                    when (kind) {
                        Kind.FALLING -> add(Event(t0 + t * dt, if (lastFall >= 0) (t - lastFall) * dt else null))
                        Kind.POSITIVE -> if (lastRise >= 0) add(Event(t0 + lastRise * dt, (t - lastRise) * dt))
                        Kind.GAP -> if (lastEdge >= 0) add(Event(t0 + lastEdge * dt, (t - lastEdge) * dt))
                        else -> {}
                    }
                    lastFall = t
                    lastEdge = t
                }
            }
        }
        return Result(out, total, lev, lo, hi)
    }
}
