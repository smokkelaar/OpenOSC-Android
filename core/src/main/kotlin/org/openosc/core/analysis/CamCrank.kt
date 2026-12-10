package org.openosc.core.analysis

import org.openosc.core.scope.Units
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Cam and crank correlation: the crankshaft's trigger wheel on CH1 (60−2, 36−1, …) and the
 * camshaft sensor on CH2. Every cam edge gets its position in crankshaft degrees after the
 * wheel's gap, over the full 720° cycle (the cam turns once per two crank revolutions). Against a
 * known-good angle for the engine, a belt or chain that has jumped a tooth, or a stretched chain,
 * shows as a cam that is late or early, without opening the engine.
 */
object CamCrank {
    data class CamEdge(val rising: Boolean, val angle: Double, val spread: Double, val count: Int)

    data class Result(
        val wheel: SpeedCheck.Wheel,
        val rpm: Double,
        /** Cam edges in crank degrees after the reference gap (0–720), each seen [CamEdge.count] times. */
        val edges: List<CamEdge>,
        /** Crank revolutions that cam edges were placed in. */
        val revolutions: Int,
    )

    fun analyze(crank: FloatArray?, cam: FloatArray?, dt: Double): Result? {
        if (crank == null || cam == null || dt <= 0) return null
        val speed = SpeedCheck.analyze(crank, dt, null) ?: return null
        val wheel = speed.wheel ?: return null
        val rpm = speed.rpm ?: return null
        val e = SpeedCheck.edges(crank, dt)
        if (e.size < wheel.slots) return null
        val periods = DoubleArray(e.size - 1) { e[it + 1] - e[it] }
        val med = periods.sorted()[periods.size / 2]
        // Slot numbers of the crank edges, counting the missing teeth, and where each gap ends.
        val slot = IntArray(e.size)
        val gapEnds = ArrayList<Int>()
        for (i in periods.indices) {
            val k = (periods[i] / med).roundToInt().coerceAtLeast(1)
            slot[i + 1] = slot[i] + k
            if (periods[i] > 1.6 * med) gapEnds += i + 1
        }
        if (gapEnds.size < 2) return null
        val camEdges = edges(cam, dt) ?: return null
        if (camEdges.isEmpty()) return null
        val degPerSlot = 360.0 / wheel.slots
        // Each cam edge: the last gap before it and its slot position since that gap's end.
        data class Placed(val rising: Boolean, val gap: Int, val angle: Double)
        val placed = ArrayList<Placed>()
        for ((t, rising) in camEdges) {
            if (t < e.first() || t >= e.last()) continue
            var i = e.binarySearch(t).let { if (it >= 0) it else -it - 2 }
            i = i.coerceIn(0, e.size - 2)
            val g = gapEnds.indexOfLast { it <= i }
            if (g < 0) continue
            val pos = slot[i] + (t - e[i]) / periods[i] * (slot[i + 1] - slot[i]) - slot[gapEnds[g]]
            placed += Placed(rising, g, pos * degPerSlot)
        }
        if (placed.isEmpty()) return null
        // Which gap starts the 720° cycle: the one where the cam is low, or else the one that the
        // first rising edge follows soonest.
        val mid = run {
            val s = cam.copyOf().also { it.sort() }
            (s[(s.size * 0.02).toInt()] + s[(s.size * 0.98).toInt().coerceAtMost(s.size - 1)]) / 2.0
        }
        fun camLowAt(gapEnd: Int): Boolean {
            val idx = (e[gapEnd] / dt).toInt().coerceIn(0, cam.size - 1)
            return cam[idx] < mid
        }
        val parity = run {
            val lows = gapEnds.indices.map { camLowAt(gapEnds[it]) }
            val even = lows.filterIndexed { i, _ -> i % 2 == 0 }
            val odd = lows.filterIndexed { i, _ -> i % 2 == 1 }
            when {
                even.all { it } && odd.none { it } -> 0
                odd.all { it } && even.none { it } -> 1
                else -> {
                    val firstRise = { p: Int -> placed.filter { it.rising && it.gap % 2 == p }.minOfOrNull { it.angle } ?: Double.MAX_VALUE }
                    if (firstRise(0) <= firstRise(1)) 0 else 1
                }
            }
        }
        val angles = placed.map { it.rising to (360.0 * Math.floorMod(it.gap - parity, 2) + it.angle) }
        // The same edge in every cycle: clusters within 10°.
        val clusters = ArrayList<MutableList<Double>>()
        val kinds = ArrayList<Boolean>()
        for ((rising, a) in angles.sortedBy { it.second }) {
            val c = clusters.indices.firstOrNull { kinds[it] == rising && abs(clusters[it].average() - a) < 10 }
            if (c == null) {
                clusters += mutableListOf(a)
                kinds += rising
            } else {
                clusters[c] += a
            }
        }
        val out = clusters.indices.map { CamEdge(kinds[it], clusters[it].average(), clusters[it].max() - clusters[it].min(), clusters[it].size) }
            .sortedBy { it.angle }
        val revs = placed.map { it.gap }.distinct().size
        return Result(wheel, rpm, out, revs)
    }

    /** Hall-sensor edges at the middle with ±20 % hysteresis: time and whether it rises. */
    private fun edges(v: FloatArray, dt: Double): List<Pair<Double, Boolean>>? {
        if (v.size < 8) return null
        val s = v.copyOf().also { it.sort() }
        val lo = s[(s.size * 0.02).toInt()]
        val hi = s[(s.size * 0.98).toInt().coerceAtMost(s.size - 1)]
        val span = hi - lo
        if (span < 0.5f) return null
        val mid = (lo + hi) / 2
        val up = mid + 0.2f * span
        val down = mid - 0.2f * span
        val out = ArrayList<Pair<Double, Boolean>>()
        var high = v[0] > mid
        for (i in 1 until v.size) {
            if (!high && v[i] >= up || high && v[i] <= down) {
                high = !high
                var k = i
                while (k > 1 && (v[k - 1] >= mid) == high) k--
                val a = v[k - 1]
                val b = v[k]
                val f = if (a != b) ((mid - a) / (b - a)).toDouble().coerceIn(0.0, 1.0) else 0.0
                out += (k - 1 + f) * dt to high
            }
        }
        return out
    }

    fun check(crank: FloatArray?, cam: FloatArray?, dt: Double, knownGood: Double?): CheckResult {
        if (crank == null || dt <= 0) return CheckResult("Waiting for a frame…", Verdict.INFO, emptyList())
        val speed = SpeedCheck.analyze(crank, dt, null)
        if (speed?.wheel == null) {
            return CheckResult(
                "Waiting for the crankshaft's trigger wheel on CH1 (a wheel with a gap, such as 60−2): crank or run the engine.",
                Verdict.INFO, emptyList(),
            )
        }
        val r = analyze(crank, cam, dt)
            ?: return CheckResult(
                "No camshaft edges on CH2: probe the cam sensor's signal wire (a Hall sensor switches between 0 and 5 or 12 V).",
                Verdict.INFO,
                listOf(CheckLine("Trigger wheel", "${speed.wheel.slots}−${speed.wheel.missing} at ${speed.rpm?.roundToInt()} rpm")),
            )
        val lines = ArrayList<CheckLine>()
        val degPerTooth = 360.0 / r.wheel.slots
        lines += CheckLine("Trigger wheel", "${r.wheel.slots}−${r.wheel.missing} at ${r.rpm.roundToInt()} rpm (${"%.0f".format(degPerTooth)}° per tooth)")
        var unsteady = false
        for (c in r.edges) {
            val v = if (c.count >= 2 && c.spread > 2.0) Verdict.WARN else Verdict.INFO
            if (v == Verdict.WARN) unsteady = true
            lines += CheckLine(
                if (c.rising) "Cam rises" else "Cam falls",
                "%.1f° (tooth %.1f)".format(c.angle, c.angle / degPerTooth) + if (c.count >= 2) ", ±%.1f° over %d".format(c.spread / 2, c.count) else "",
                v,
            )
        }
        val rises = r.edges.filter { it.rising }
        var verdict = Verdict.INFO
        var summary: String
        if (knownGood != null && rises.isNotEmpty()) {
            // The rising edge nearest the known-good angle, around the 720° cycle.
            fun wrap(d: Double): Double {
                var x = d % 720.0
                if (x > 360) x -= 720
                if (x < -360) x += 720
                return x
            }
            val best = rises.minBy { abs(wrap(it.angle - knownGood)) }
            val dev = wrap(best.angle - knownGood)
            val teeth = dev / degPerTooth
            verdict = when {
                abs(dev) < 3 -> Verdict.GOOD
                abs(teeth) < 0.75 -> Verdict.WARN
                else -> Verdict.BAD
            }
            val late = if (dev > 0) "late" else "early"
            lines += CheckLine("Against known-good", "%+.1f° (%+.1f teeth)".format(dev, teeth), verdict)
            summary = when (verdict) {
                Verdict.GOOD -> "Cam timing matches the known-good angle (%+.1f°).".format(dev)
                Verdict.WARN -> "The cam is %.1f° %s: a stretched chain, a worn tensioner or guide, or a cam adjuster (VVT) that is not parked.".format(abs(dev), late)
                else -> "The cam is %.1f° %s, %d %s of the crank wheel: the belt or chain has probably jumped.".format(
                    abs(dev), late, abs(teeth).roundToInt(), if (abs(teeth).roundToInt() == 1) "tooth" else "teeth",
                )
            }
        } else {
            summary = if (rises.isNotEmpty()) {
                "First cam rising edge %.1f° after the gap. Enter the known-good angle for this engine to compare.".format(rises.first().angle)
            } else {
                "Cam edges placed; enter the known-good angle for this engine to compare."
            }
        }
        if (unsteady && verdict != Verdict.BAD) {
            verdict = Verdict.WARN
            summary = "Cam edges move between cycles: an adjuster (VVT) at work, a loose sensor or a damaged reluctor. " + summary
        }
        return CheckResult(summary, verdict, lines)
    }

    /**
     * The demo engine at 850 rpm: a 60−2 crank wheel on CH1 and a Hall cam sensor on CH2, high from
     * 40° to 400° of the 720° cycle (DEMO:CAR CAMCRANK). CAMJUMP: the belt has jumped two teeth (12° late).
     */
    fun demoCam(t: Double, late: Double = 0.0): Double {
        val rev = 60.0 / 850.0
        var x = (t / (2 * rev)) % 1.0
        if (x < 0) x += 1.0
        // The crank gap ends at 0° of each revolution: wheelSignal's slot 0 starts there.
        val deg = x * 720.0
        val a = 40.0 + late
        val b = 400.0 + late
        return if (deg >= a && deg < b) 5.0 else 0.1
    }

    fun demoCrank(t: Double): Double = SpeedCheck.wheelSignal(t, 850.0, 60, 2, 3.0)
}
