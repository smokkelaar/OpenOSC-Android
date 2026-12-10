package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A speed sensor: a Hall or optical pickup with so many pulses per revolution, or an inductive
 * pickup on a toothed wheel. A trigger wheel with missing teeth (a crankshaft's 60−2 or 36−1)
 * is recognised from the gap, which also gives the speed without knowing the tooth count.
 */
object SpeedCheck {
    data class Wheel(val slots: Int, val missing: Int)

    data class Result(
        val pulseHz: Double,
        val rpm: Double?,
        val wheel: Wheel?,
        /** Spread of the tooth periods (gaps left out), as a share of the median. */
        val jitter: Double,
        val revolutions: Int,
    )

    /** Rising crossings of the middle with ±20 % hysteresis, in seconds (interpolated). */
    internal fun edges(v: FloatArray, dt: Double): List<Double> {
        if (v.size < 8) return emptyList()
        val s = v.copyOf().also { it.sort() }
        val lo = s[(s.size * 0.02).toInt()]
        val hi = s[(s.size * 0.98).toInt().coerceAtMost(s.size - 1)]
        val span = hi - lo
        if (span <= 1e-4f) return emptyList()
        val mid = (lo + hi) / 2
        val upTh = mid + 0.2f * span
        val dnTh = mid - 0.2f * span
        val out = ArrayList<Double>()
        var armed = v[0] < dnTh
        for (i in 1 until v.size) {
            if (!armed) {
                if (v[i] < dnTh) armed = true
                continue
            }
            if (v[i] >= upTh) {
                // Interpolate the crossing of the middle between the last samples around it.
                var k = i
                while (k > 0 && v[k - 1] >= mid) k--
                val a = v[(k - 1).coerceAtLeast(0)]
                val b = v[k]
                val f = if (b != a) ((mid - a) / (b - a)).toDouble().coerceIn(0.0, 1.0) else 0.0
                out += (k - 1 + f) * dt
                armed = false
            }
        }
        return out
    }

    fun analyze(v: FloatArray?, dt: Double, pulsesPerRev: Int?): Result? {
        if (v == null || dt <= 0) return null
        val e = edges(v, dt)
        if (e.size < 4) return null
        val periods = DoubleArray(e.size - 1) { e[it + 1] - e[it] }
        val med = periods.sorted()[periods.size / 2]
        if (med <= 0) return null
        // Gaps: a period of two or more tooth periods is where teeth are missing.
        val gaps = periods.indices.filter { periods[it] > 1.6 * med }
        var wheel: Wheel? = null
        var rpm: Double? = null
        var revs = 0
        if (gaps.size >= 2) {
            val counts = ArrayList<Pair<Int, Double>>() // slots per revolution, its duration
            for (k in 0 until gaps.size - 1) {
                val a = gaps[k]
                val b = gaps[k + 1]
                var slots = 0
                var time = 0.0
                for (i in a until b) {
                    slots += (periods[i] / med).roundToInt()
                    time += periods[i]
                }
                counts += slots to time
            }
            // The same count every revolution: a trigger wheel.
            val slots = counts.groupingBy { it.first }.eachCount().maxBy { it.value }.key
            val missing = (periods[gaps[0]] / med).roundToInt() - 1
            if (missing in 1..3 && slots >= 8 && counts.count { it.first == slots } * 2 >= counts.size) {
                wheel = Wheel(slots, missing)
                val revTime = counts.filter { it.first == slots }.map { it.second }.average()
                rpm = 60.0 / revTime
                revs = counts.size
            }
        }
        if (rpm == null && pulsesPerRev != null && pulsesPerRev > 0) rpm = 60.0 / (med * pulsesPerRev)
        val normal = periods.filterIndexed { i, _ -> i !in gaps }
        val mean = normal.average()
        val sd = sqrt(normal.sumOf { (it - mean) * (it - mean) } / normal.size)
        return Result(1 / med, rpm, wheel, sd / med, revs)
    }

    fun check(v: FloatArray?, dt: Double, pulsesPerRev: Int?): CheckResult {
        val r = analyze(v, dt, pulsesPerRev)
            ?: return CheckResult("Waiting for pulses (turn the shaft; slow speeds need a longer time base).", Verdict.INFO, emptyList())
        val lines = ArrayList<CheckLine>()
        lines += CheckLine("Pulse rate", Units.format(r.pulseHz, "Hz", 4))
        r.wheel?.let { w -> lines += CheckLine("Trigger wheel", "${w.slots}−${w.missing} (${w.slots - w.missing} teeth)", Verdict.GOOD) }
        r.rpm?.let { lines += CheckLine("Speed", "${it.roundToInt()} rpm", Verdict.GOOD) }
        val jv = when {
            r.jitter > 0.08 -> Verdict.BAD
            r.jitter > 0.03 -> Verdict.WARN
            else -> Verdict.GOOD
        }
        lines += CheckLine("Tooth spacing spread", "%.1f %%".format(100 * r.jitter), jv)
        val summary = when {
            jv == Verdict.BAD -> "Uneven pulses: a damaged tooth, a loose sensor or a speed that changes a lot."
            r.wheel != null -> "Trigger wheel ${r.wheel.slots}−${r.wheel.missing} at ${r.rpm!!.roundToInt()} rpm."
            r.rpm != null -> "${r.rpm.roundToInt()} rpm."
            else -> "Enter the pulses per revolution to get the speed."
        }
        val verdict = if (jv == Verdict.GOOD) (if (r.rpm != null) Verdict.GOOD else Verdict.INFO) else jv
        return CheckResult(summary, verdict, lines)
    }

    /** A crankshaft trigger wheel seen by an inductive pickup (for the demo and tests). */
    fun wheelSignal(t: Double, rpm: Double, slots: Int, missing: Int, amp: Double): Double {
        val rev = 60.0 / rpm
        var x = (t / rev) % 1.0
        if (x < 0) x += 1.0
        val slot = x * slots
        val k = slot.toInt()
        if (k >= slots - missing) {
            // Across the gap the pickup sees a longer, stronger swing.
            val g = (slot - (slots - missing)) / missing
            return -amp * 1.4 * kotlin.math.sin(PI_ * g)
        }
        return amp * kotlin.math.sin(2 * PI_ * (slot - k))
    }

    private const val PI_ = Math.PI
}
