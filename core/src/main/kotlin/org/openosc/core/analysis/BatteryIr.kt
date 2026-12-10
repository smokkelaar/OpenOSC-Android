package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max

/**
 * A battery's internal resistance from a load step, as the battery testers for 18650 cells and
 * packs do it: CH1 on the battery's own terminals, a known load resistor switched on for a second
 * or two while the scope rolls. The instant drop when the load goes on (and the instant rise when
 * it goes off) is the ohmic resistance; the further sag while it stays on is the polarisation of
 * the chemistry. A cell's resistance rises with age, so a reading compared with a new cell's, or
 * with its datasheet, tells how worn it is.
 */
object BatteryIr {
    data class Result(
        /** Open-circuit voltage before the load. */
        val open: Double,
        /** Voltage just after the load went on, and just before it went off. */
        val loadedStart: Double,
        val loadedEnd: Double,
        /** Voltage just after the load went off, when there is an off step. */
        val afterOff: Double?,
        val current: Double,
        /** Ohmic resistance from the step on, and from the step off (Ω). */
        val ohmicOn: Double,
        val ohmicOff: Double?,
        /** Resistance including the sag while loaded (Ω). */
        val total: Double,
        /** How long the load was on (s), when the off step is in the record. */
        val loadTime: Double?,
    )

    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)

    /** "2.2/3.7": the load resistor (Ω) and the battery's voltage (V, optional). */
    fun parse(text: String): Pair<Double?, Double?> {
        val parts = text.split('/', ',', ';', ' ').filter { it.isNotBlank() }
        return parts.getOrNull(0)?.let { Units.parse(it) }?.takeIf { it > 0 } to
            parts.getOrNull(1)?.let { Units.parse(it) }?.takeIf { it > 0 }
    }

    fun analyze(v: FloatArray?, dt: Double, load: Double): Result? {
        if (v == null || v.size < 200 || dt <= 0 || load <= 0) return null
        val n = v.size
        // Steps between the means of k samples on either side (about 10 ms).
        val k = max(3, (0.01 / dt).toInt()).coerceAtMost(n / 20)
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + v[i]
        fun mean(a: Int, b: Int) = (prefix[b] - prefix[a]) / (b - a)
        var onAt = -1
        var onStep = 0.0
        for (i in k..n - k) {
            val d = mean(i, i + k) - mean(i - k, i)
            if (d < onStep) {
                onStep = d
                onAt = i
            }
        }
        if (onAt < 0) return null
        // The noise of one sample from the steps between neighbours; a difference of two means
        // of k samples has sqrt(2/k) of it.
        var sq = 0.0
        for (i in 1 until n) sq += (v[i] - v[i - 1]).toDouble().let { it * it }
        val sigma = kotlin.math.sqrt(sq / (n - 1) / 2)
        if (-onStep < max(5 * sigma * kotlin.math.sqrt(2.0 / k), 0.002)) return null
        var offAt = -1
        var offStep = 0.0
        for (i in onAt + 2 * k..n - k) {
            val d = mean(i, i + k) - mean(i - k, i)
            if (d > offStep) {
                offStep = d
                offAt = i
            }
        }
        // The load going off lifts the voltage by about as much as it fell.
        if (offStep < max(0.5 * -onStep, 5 * sigma * kotlin.math.sqrt(2.0 / k))) offAt = -1
        // Levels are means over about 20 ms: an 8-bit step is a large part of a small cell's
        // drop, and the noise between codes averages out (a median would stick to one code).
        // The step's own sample may sit halfway: skip one on each side.
        val endLoad = if (offAt > 0) offAt - 1 else n
        val span = ((endLoad - onAt) / 3).coerceAtLeast(2)
        val m = max(k, (0.02 / dt).toInt()).coerceAtMost(span)
        if (onAt < 2 * k) return null
        val open = mean((onAt - 1 - 5 * m).coerceAtLeast(0), onAt - 1)
        val loadedStart = mean(onAt + 1, (onAt + 1 + m).coerceAtMost(n))
        val loadedEnd = mean((endLoad - m).coerceAtLeast(onAt + 1), endLoad)
        val afterOff = if (offAt > 0 && offAt + 1 + m <= n) mean(offAt + 1, offAt + 1 + m) else null
        val i1 = loadedStart / load
        val i2 = loadedEnd / load
        if (i1 <= 0 || i2 <= 0) return null
        return Result(
            open = open,
            loadedStart = loadedStart,
            loadedEnd = loadedEnd,
            afterOff = afterOff,
            current = i1,
            ohmicOn = (open - loadedStart) / i1,
            ohmicOff = afterOff?.let { (it - loadedEnd) / i2 },
            total = (open - loadedEnd) / i2,
            loadTime = if (offAt > 0) (offAt - onAt) * dt else null,
        )
    }

    fun check(v: FloatArray?, dt: Double, load: Double?): CheckResult {
        if (load == null) return CheckResult("Enter the load resistor (and the battery's voltage), e.g. 2.2/3.7.", Verdict.INFO, emptyList())
        val r = analyze(v, dt, load) ?: return CheckResult(
            "Waiting for a load step: connect the load for a second or two, then disconnect it.",
            Verdict.INFO, emptyList(),
        )
        val lines = mutableListOf(
            CheckLine("Open circuit", fmt(r.open, "V", 4)),
            CheckLine("Under load", "${fmt(r.loadedStart, "V", 4)} → ${fmt(r.loadedEnd, "V", 4)}"),
            CheckLine("Current", fmt(r.current, "A")),
            CheckLine("Ohmic (load on)", fmt(r.ohmicOn, "Ω")),
        )
        r.ohmicOff?.let { lines += CheckLine("Ohmic (load off)", fmt(it, "Ω")) }
        lines += CheckLine("With the sag", fmt(r.total, "Ω") + (r.loadTime?.let { " after ${fmt(it, "s", 2)}" } ?: ""))
        lines += CheckLine("Typical", "Li-ion 18650 20–60 mΩ, NiMH AA 20–60 mΩ, alkaline AA 150–300 mΩ, car battery 3–10 mΩ")
        // The two ohmic readings should agree; a large difference means the contacts moved.
        val agree = r.ohmicOff == null || abs(r.ohmicOff - r.ohmicOn) <= 0.25 * max(r.ohmicOn, r.ohmicOff) + 0.002
        val summary = "Internal resistance ${fmt(r.ohmicOn, "Ω")} at ${fmt(r.current, "A")}" +
            (if (r.total > r.ohmicOn * 1.05) ", ${fmt(r.total, "Ω")} with the sag of the chemistry" else "") + ". " +
            if (agree) "Compare with the datasheet or a new cell: it rises as the battery wears." else
                "The steps on and off disagree: clip the probe to the battery's own terminals, not the load's wires, and keep the contacts still."
        return CheckResult(summary, if (agree) Verdict.INFO else Verdict.WARN, lines)
    }

    /**
     * The demo cell (V at time [t]): an 18650 at 3.9 V with 35 mΩ ohmic and 25 mΩ of polarisation
     * (0.3 s), on a 2.2 Ω load for 1.5 s out of every 4 s.
     */
    fun demoCell(t: Double): Double {
        val e0 = 3.9
        val rOhm = 0.035
        val rPol = 0.025
        val i = e0 / (2.2 + rOhm + rPol)
        val tp = t - floor(t / 4.0) * 4.0
        return when {
            tp < 1.0 -> e0 - i * rPol * exp(-(tp + 1.5) / 0.3) * (1 - exp(-1.5 / 0.3))
            tp < 2.5 -> e0 - i * rOhm - i * rPol * (1 - exp(-(tp - 1.0) / 0.3))
            else -> e0 - i * rPol * exp(-(tp - 2.5) / 0.3) * (1 - exp(-1.5 / 0.3))
        }
    }
}
