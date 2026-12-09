package org.openosc.core.analysis

import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind

/** A low (or, inverted, high) pulse: from its leading to its trailing crossing, seconds. */
internal class Pulse(val start: Double, val end: Double) {
    val width: Double get() = end - start
}

/**
 * Protocol decoders that run in Kotlin: slow single-wire protocols where the timing of each
 * pulse carries the bits, so there is nothing for the native code to speed up.
 */
object SoftDecoders {
    /** Pulses of the active level ([activeLow]: below [threshold]), with interpolated edges. */
    internal fun pulses(v: FloatArray, t0: Double, dt: Double, threshold: Float, activeLow: Boolean): List<Pulse> {
        val out = ArrayList<Pulse>()
        if (v.size < 2) return out
        fun active(x: Float) = if (activeLow) x < threshold else x > threshold
        fun cross(i: Int): Double {
            val a = v[i - 1]
            val b = v[i]
            val f = if (b != a) ((threshold - a) / (b - a)).toDouble().coerceIn(0.0, 1.0) else 0.5
            return t0 + (i - 1 + f) * dt
        }
        var inPulse = active(v[0])
        var start = if (inPulse) Double.NaN else 0.0 // a pulse running at the start has no known start
        for (i in 1 until v.size) {
            val a = active(v[i])
            if (a && !inPulse) {
                start = cross(i)
                inPulse = true
            } else if (!a && inPulse) {
                if (!start.isNaN()) out += Pulse(start, cross(i))
                inPulse = false
            }
        }
        return out
    }

    /**
     * 1-Wire at standard speed: resets (≥ 400 µs low), presence pulses, and bytes from the
     * time slots (a low shorter than 15 µs is a 1, longer a 0), least significant bit first.
     */
    fun decodeOneWire(v: FloatArray, t0: Double, dt: Double, threshold: Float): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val ps = pulses(v, t0, dt, threshold, activeLow = true)
        var bits = 0
        var value = 0
        var byteStart = 0.0
        var i = 0
        while (i < ps.size) {
            val p = ps[i]
            when {
                p.width >= 400e-6 -> {
                    out += DecodedItem(p.start, p.end, 0, DecodedKind.RESET)
                    bits = 0
                    value = 0
                    // A device answers 15–60 µs after the release with a 60–240 µs low.
                    val next = ps.getOrNull(i + 1)
                    if (next != null && next.start - p.end in 5e-6..80e-6 && next.width in 50e-6..300e-6) {
                        out += DecodedItem(next.start, next.end, 1, DecodedKind.PRESENCE)
                        i++
                    } else {
                        out += DecodedItem(p.end, p.end + 240e-6, 0, DecodedKind.PRESENCE, nack = true)
                    }
                }
                p.width in 0.5e-6..130e-6 -> {
                    if (bits == 0) byteStart = p.start
                    if (p.width < 15e-6) value = value or (1 shl bits)
                    bits++
                    if (bits == 8) {
                        out += DecodedItem(byteStart, p.start + 60e-6, value, DecodedKind.DATA)
                        bits = 0
                        value = 0
                    }
                }
                else -> {
                    bits = 0
                    value = 0
                }
            }
            i++
        }
        return out
    }

    /**
     * NEC infrared remotes, on the output of an IR receiver module (active low): a 9 ms burst
     * and 4.5 ms space, then 32 bits by the length of the space after each 560 µs burst
     * (560 µs = 0, 1690 µs = 1), least significant bit first: address, inverted address
     * (or the high byte of a 16-bit address), command, inverted command. A 9 ms burst with a
     * 2.25 ms space is a repeat.
     */
    fun decodeNec(v: FloatArray, t0: Double, dt: Double, threshold: Float, activeLow: Boolean = true): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val ps = pulses(v, t0, dt, threshold, activeLow)
        var i = 0
        while (i < ps.size) {
            val lead = ps[i]
            if (lead.width !in 7.5e-3..10.5e-3) {
                i++
                continue
            }
            val next = ps.getOrNull(i + 1)
            val space = next?.let { it.start - lead.end }
            if (next != null && space != null && space in 1.8e-3..2.8e-3 && next.width in 0.3e-3..0.9e-3) {
                out += DecodedItem(lead.start, next.end, 0, DecodedKind.REPEAT)
                i += 2
                continue
            }
            if (space == null || space !in 3.5e-3..5.5e-3) {
                i++
                continue
            }
            // 32 data bursts follow, then a stop burst.
            var bitsValue = 0L
            var n = 0
            var j = i + 1
            var ok = true
            while (n < 32) {
                val b = ps.getOrNull(j)
                val c = ps.getOrNull(j + 1)
                if (b == null || c == null || b.width !in 0.3e-3..0.9e-3) {
                    ok = false
                    break
                }
                val gap = c.start - b.end
                when {
                    gap in 0.3e-3..0.9e-3 -> Unit
                    gap in 1.3e-3..2.1e-3 -> bitsValue = bitsValue or (1L shl n)
                    else -> {
                        ok = false
                        break
                    }
                }
                n++
                j++
            }
            if (!ok) {
                i++
                continue
            }
            val b0 = (bitsValue and 0xFF).toInt()
            val b1 = (bitsValue shr 8 and 0xFF).toInt()
            val b2 = (bitsValue shr 16 and 0xFF).toInt()
            val b3 = (bitsValue shr 24 and 0xFF).toInt()
            val stop = ps[j]
            val addrEnd = ps[i + 17].start
            val address = if (b0 xor b1 == 0xFF) b0 else b0 or (b1 shl 8)
            out += DecodedItem(lead.start, addrEnd, address, DecodedKind.DEVICE)
            out += DecodedItem(addrEnd, stop.end, b2, DecodedKind.DATA, framingError = b2 xor b3 != 0xFF)
            i = j + 1
        }
        return out
    }
}
