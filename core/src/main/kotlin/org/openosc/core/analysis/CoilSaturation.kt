package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow

/**
 * The pulse test for coils (inductor saturation): a MOSFET, driven by short pulses from the
 * generator, puts a supply across the coil, and CH1 watches the current through a small shunt.
 * While the core holds, the current rises in a straight line (di/dt = V/L); as it saturates,
 * the inductance falls and the ramp bends upwards. The phone fits the straight part for L and
 * finds the currents at which L has fallen 20 % and by half.
 */
object CoilSaturation {
    data class Result(
        /** Peak current of the pulse (A). */
        val peak: Double,
        /** Initial slope (A/s). */
        val slope: Double,
        /** Inductance from the initial slope and the supply (H), when the supply is known. */
        val inductance: Double?,
        /** Current at which the slope is 1.25× the initial one (L down 20 %). */
        val i20: Double?,
        /** Current at which the slope has doubled (L halved). */
        val i50: Double?,
        /** Pulse length from 5 % to the peak (s). */
        val width: Double,
    )

    private fun fmt(v: Double?, unit: String, digits: Int = 3) = Units.format(v, unit, digits)

    /** "0.1/12": the shunt (Ω) and the supply (V); either may be missing. */
    fun parse(text: String): Pair<Double?, Double?> {
        val parts = text.split('/', ',', ';', ' ').filter { it.isNotBlank() }
        return parts.getOrNull(0)?.let { Units.parse(it) }?.takeIf { it > 0 } to
            parts.getOrNull(1)?.let { Units.parse(it) }?.takeIf { it > 0 }
    }

    fun analyze(v: FloatArray?, dt: Double, shunt: Double, supply: Double?): Result? {
        if (v == null || v.size < 100 || dt <= 0 || shunt <= 0) return null
        val n = v.size
        val w = (n / 500).coerceIn(1, 16)
        val head = (n / 20).coerceAtLeast(5)
        val sorted = v.copyOfRange(0, head).also { it.sort() }
        val base = sorted[head / 2].toDouble()
        // Current, smoothed a little.
        val i = DoubleArray(n)
        var acc = 0.0
        for (k in 0 until n) {
            acc += v[k]
            if (k >= w) acc -= v[k - w]
            i[k] = (acc / minOf(k + 1, w) - base) / shunt
        }
        var top = 0
        for (k in 1 until n) if (i[k] > i[top]) top = k
        val peak = i[top]
        var noise = 0.0
        for (k in w until head) noise = max(noise, kotlin.math.abs(i[k]))
        if (peak <= 0 || peak < 8 * noise) return null
        var s0 = top
        while (s0 > 0 && i[s0 - 1] > 0.05 * peak) s0--
        if (top - s0 < 10) return null
        // Slopes from a straight-line fit over a short window.
        val m = max(4, (top - s0) / 30)
        fun slopeAt(c: Int): Double {
            val a = (c - m).coerceAtLeast(s0)
            val b = (c + m).coerceAtMost(top)
            if (b - a < 2) return 0.0
            var sx = 0.0
            var sy = 0.0
            for (k in a..b) {
                sx += k
                sy += i[k]
            }
            val cnt = b - a + 1
            val mx = sx / cnt
            val my = sy / cnt
            var sxy = 0.0
            var sxx = 0.0
            for (k in a..b) {
                sxy += (k - mx) * (i[k] - my)
                sxx += (k - mx) * (k - mx)
            }
            return sxy / sxx / dt
        }
        // The straight part: the first third of the pulse in time, after the MOSFET has turned on.
        // (By current it could already be saturating, when a long pulse drives the core deep.)
        val len = top - s0
        val straight = (s0 + len / 20..s0 + len * 35 / 100).toList()
        if (straight.size < 3) return null
        val slopes = straight.map { slopeAt(it) }.sorted()
        val slope0 = slopes[slopes.size / 2]
        if (slope0 <= 0) return null
        var i20: Double? = null
        var i50: Double? = null
        val from = straight.last()
        for (k in from..top) {
            val s = slopeAt(k)
            if (i20 == null && s >= 1.25 * slope0) i20 = i[k]
            if (i50 == null && s >= 2 * slope0) {
                i50 = i[k]
                break
            }
        }
        return Result(peak, slope0, supply?.let { it / slope0 }, i20, i50, (top - s0) * dt)
    }

    fun check(v: FloatArray?, dt: Double, shunt: Double?, supply: Double?): CheckResult {
        if (shunt == null) return CheckResult("Enter the shunt resistor (and the supply), e.g. 0.1/12.", Verdict.INFO, emptyList())
        val r = analyze(v, dt, shunt, supply)
            ?: return CheckResult("Waiting for a current pulse on CH1 (the generator's pulses on the MOSFET's gate).", Verdict.INFO, emptyList())
        val lines = mutableListOf(
            CheckLine("Peak current", fmt(r.peak, "A")),
            CheckLine("Pulse", fmt(r.width, "s")),
            CheckLine("Initial di/dt", fmt(r.slope * 1e-6, "A/µs")),
        )
        lines += CheckLine("Inductance", r.inductance?.let { fmt(it, "H") } ?: "enter the supply voltage")
        lines += CheckLine("L down 20 % at", r.i20?.let { fmt(it, "A") } ?: "not reached", if (r.i20 == null) Verdict.GOOD else Verdict.WARN)
        lines += CheckLine("L halved at", r.i50?.let { fmt(it, "A") } ?: "not reached", if (r.i50 == null) Verdict.GOOD else Verdict.BAD)
        val (summary, verdict) = when {
            r.i50 != null -> "Saturates: L is down 20 %% at %s and halved at %s. Keep the peak current below %s.".format(
                fmt(r.i20, "A"), fmt(r.i50, "A"), fmt(r.i20, "A"),
            ) to Verdict.BAD
            r.i20 != null -> "Starts to saturate: L is down 20 %% at %s; the peak of %s is near its limit.".format(fmt(r.i20, "A"), fmt(r.peak, "A")) to Verdict.WARN
            else -> "No saturation up to %s: the ramp stays straight%s. Lengthen the pulse to find the limit.".format(
                fmt(r.peak, "A"), r.inductance?.let { ", L = ${fmt(it, "H")}" } ?: "",
            ) to Verdict.GOOD
        }
        return CheckResult(summary, verdict, lines)
    }

    private val tables = HashMap<String, DoubleArray>()

    /**
     * The demo coil on a 0.1 Ω shunt (V at time [t]): 100 µH from 12 V in 30 µs pulses every
     * 1 ms. GOOD saturates far above the test (8 A); SAT at about 2.5 A.
     */
    fun demoShunt(kind: String, t: Double): Double {
        val step = 10e-9
        val table = synchronized(tables) {
            tables.getOrPut(kind) {
                val isat = if (kind == "SAT") 2.5 else 8.0
                var cur = 0.0
                DoubleArray(3001) { k ->
                    if (k > 0) {
                        val l = 100e-6 / (1 + (cur / isat).pow(4))
                        cur = minOf(cur + 12.0 / l * step, 10.0)
                    }
                    cur
                }
            }
        }
        val tp = t - floor(t / 1e-3) * 1e-3
        val on = 30e-6
        val iOn = table.last()
        val cur = when {
            tp < on -> {
                val x = tp / step
                val k = x.toInt().coerceAtMost(table.size - 2)
                table[k] + (table[k + 1] - table[k]) * (x - k)
            }
            // A freewheeling diode and a zener take the current down in about 2 µs.
            tp < on + 2e-6 -> iOn * (1 - (tp - on) / 2e-6)
            else -> 0.0
        }
        return 0.1 * cur
    }
}
