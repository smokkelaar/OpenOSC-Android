package org.openosc.core.analysis

import org.openosc.core.analysis.Protocols.text
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind
import kotlin.math.abs
import kotlin.math.roundToInt

/** Protocols read from the edges themselves: their own line codes, or a clock beside the data. */
internal object SignalProtocols {
    private class Bit(val value: Int, val start: Double, val end: Double)

    private fun List<Bit>.number(from: Int, count: Int, lsbFirst: Boolean = false): Int {
        var v = 0
        for (k in 0 until count) v = if (lsbFirst) v or (this[from + k].value shl k) else (v shl 1) or this[from + k].value
        return v
    }

    private fun List<Bit>.span(from: Int, to: Int, s: String, bad: Boolean = false) = text(this[from].start, this[to].end, s, bad)

    // ---------------------------------------------------------------- Manchester codes

    /**
     * The half-bit levels of a burst from run [from]: each run is one or two halves of [half]
     * seconds (up to [longest]). It ends at a longer run, which gives the last bit its second half.
     */
    private fun halves(runs: List<Run>, from: Int, half: Double, longest: Int = 2): List<Pair<Boolean, Double>> {
        val out = ArrayList<Pair<Boolean, Double>>()
        for (k in from until runs.size) {
            val r = runs[k]
            val n = (r.width / half).roundToInt()
            if (n > longest || k == runs.size - 1) {
                out += r.high to r.start
                return out
            }
            if (n < 1 || abs(r.width - n * half) > 0.4 * half) return out
            repeat(n) { out += r.high to r.start + it * half }
        }
        return out
    }

    // ---------------------------------------------------------------- RC-5

    private val rcCommands = mapOf(
        12 to "standby", 13 to "mute", 16 to "volume +", 17 to "volume −", 32 to "channel +", 33 to "channel −", 53 to "play", 54 to "stop",
    )

    fun rc5(runs: List<Run>, activeLow: Boolean): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val half = 889e-6
        var i = 1
        while (i < runs.size) {
            val idle = runs[i - 1]
            // The first half of the first start bit is a space: it merges with the pause before it.
            if (runs[i].high == activeLow || idle.width < 3 * half) {
                i++
                continue
            }
            val h = listOf(activeLow to runs[i].start - half) + halves(runs, i, half)
            val bits = ArrayList<Bit>()
            for (k in 0 until 14) {
                if (2 * k + 1 >= h.size) break
                val a = h[2 * k].first != activeLow
                val b = h[2 * k + 1].first != activeLow
                if (a == b) break
                bits += Bit(if (b) 1 else 0, h[2 * k].second, h[2 * k].second + 2 * half)
            }
            if (bits.size == 14 && bits[0].value == 1) {
                val command = bits.number(8, 6) or if (bits[1].value == 0) 64 else 0
                out += bits.span(0, 2, "toggle ${bits[2].value}")
                out += bits.span(3, 7, "device ${bits.number(3, 5)}")
                out += bits.span(8, 13, "key $command" + (rcCommands[command]?.let { " ($it)" } ?: ""))
                while (i < runs.size && runs[i].start < bits.last().end) i++
            }
            i++
        }
        return out
    }

    // ---------------------------------------------------------------- RC-6 mode 0

    fun rc6(runs: List<Run>, activeLow: Boolean): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val half = 444.4e-6
        var i = 0
        while (i + 2 < runs.size) {
            val lead = runs[i]
            if (lead.high == activeLow || abs(lead.width - 6 * half) > half || abs(runs[i + 1].width - 2 * half) > 0.5 * half) {
                i++
                continue
            }
            val h = halves(runs, i + 2, half, longest = 3)
            val bits = ArrayList<Bit>()
            var p = 0
            for (k in 0 until 21) {
                // The toggle bit after the start bit and three mode bits is twice as long.
                val n = if (k == 4) 2 else 1
                if (p + n >= h.size) break
                val a = h[p].first != activeLow
                val b = h[p + n].first != activeLow
                if (a == b) break
                bits += Bit(if (a) 1 else 0, h[p].second, h[p].second + 2 * n * half)
                p += 2 * n
            }
            if (bits.size == 21 && bits[0].value == 1) {
                val command = bits.number(13, 8)
                out += text(lead.start, bits[0].end, "RC-6")
                out += bits.span(1, 3, "mode ${bits.number(1, 3)}")
                out += bits.span(4, 4, "toggle ${bits[4].value}")
                out += bits.span(5, 12, "device ${bits.number(5, 8)}")
                out += bits.span(13, 20, "key $command" + (rcCommands[command]?.let { " ($it)" } ?: ""))
                while (i < runs.size && runs[i].start < bits.last().end) i++
            }
            i++
        }
        return out
    }

    // ---------------------------------------------------------------- DALI

    fun dali(runs: List<Run>, idleLow: Boolean): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val half = 416.67e-6
        var i = 1
        while (i < runs.size) {
            if (runs[i].high != idleLow || runs[i - 1].width < 4 * half) {
                i++
                continue
            }
            val h = halves(runs, i, half)
            val bits = ArrayList<Bit>()
            var k = 0
            while (2 * k + 1 < h.size) {
                val a = h[2 * k].first != idleLow
                val b = h[2 * k + 1].first != idleLow
                if (a == b) break
                // A one goes from low to high in the middle.
                bits += Bit(if (b) 1 else 0, h[2 * k].second, h[2 * k].second + 2 * half)
                k++
            }
            if (bits.isNotEmpty() && bits[0].value == 1) {
                when (bits.size) {
                    9 -> out += bits.span(1, 8, bits.number(1, 8).let { "answer $it" + if (it == 255) " (yes)" else "" })
                    17 -> {
                        val address = bits.number(1, 8)
                        out += bits.span(1, 8, daliAddress(address))
                        out += bits.span(9, 16, daliCommand(address, bits.number(9, 8)))
                    }
                    25 -> for (b in 0..2) out += DecodedItem(bits[1 + 8 * b].start, bits[8 + 8 * b].end, bits.number(1 + 8 * b, 8), DecodedKind.DATA)
                    else -> if (bits.size > 4) out += bits.span(0, bits.size - 1, "${bits.size - 1} bits", bad = true)
                }
                while (i < runs.size && runs[i].start < bits.last().end - half / 2) i++
            } else {
                i++
            }
        }
        return out
    }

    private fun daliAddress(a: Int): String = when {
        a and 0xFE == 0xFE -> "all"
        a and 0x80 == 0 -> "lamp ${a shr 1 and 63}"
        a and 0xE0 == 0x80 -> "group ${a shr 1 and 15}"
        else -> "special %02X".format(a)
    }

    private fun daliCommand(address: Int, c: Int): String {
        val special = address and 0x80 != 0 && address and 0xE0 != 0x80 && address and 0xFE != 0xFE
        return when {
            special -> "%02X".format(c)
            address and 1 == 0 -> if (c == 255) "stop fading" else "level $c"
            c in 16..31 -> "scene ${c - 16}"
            else -> when (c) {
                0 -> "off"; 1 -> "up"; 2 -> "down"; 3 -> "step up"; 4 -> "step down"; 5 -> "maximum"; 6 -> "minimum"; 7 -> "step down and off"; 8 -> "on and step up"
                32 -> "reset"; 0x90 -> "status?"; 0x91 -> "ballast there?"; 0x92 -> "lamp failure?"; 0x93 -> "lamp on?"; 0x99 -> "device type?"; 0xA0 -> "level?"; 0xA1 -> "maximum?"; 0xA2 -> "minimum?"
                else -> "command $c"
            }
        }
    }

    // ---------------------------------------------------------------- WS2812

    fun ws2812(runs: List<Run>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val bits = ArrayList<Bit>()
        fun flush() {
            val size = if (bits.size % 24 != 0 && bits.size % 32 == 0) 32 else 24
            for (k in 0 until bits.size / size) {
                val g = bits.number(k * size, 8)
                val r = bits.number(k * size + 8, 8)
                val b = bits.number(k * size + 16, 8)
                val white = if (size == 32) "%02X".format(bits.number(k * size + 24, 8)) else ""
                out += bits.span(k * size, k * size + size - 1, "${k + 1} #%02X%02X%02X$white".format(r, g, b))
            }
            val rest = bits.size % size
            if (rest != 0) out += bits.span(bits.size - rest, bits.size - 1, "$rest bits", bad = true)
            bits.clear()
        }
        // A capture that starts in the middle has no first LED to count from.
        var synced = false
        for ((i, r) in runs.withIndex()) {
            if (!r.high) {
                if (r.width > 4e-6) { // The reset is 50 µs or longer, but a capture may show only its end.
                    flush()
                    synced = true
                }
                continue
            }
            if (i == 0 || i == runs.size - 1) continue
            if (r.width > 5e-6) {
                bits.clear()
                synced = false
            } else if (synced) {
                bits += Bit(if (r.width > 0.5e-6) 1 else 0, r.start, runs[i + 1].end.coerceAtMost(r.start + 1.25e-6))
            }
        }
        // The last LED may be cut by the end of the capture.
        while (bits.size % 8 != 0) bits.removeAt(bits.size - 1)
        flush()
        return out
    }

    // ---------------------------------------------------------------- SENT (SAE J2716)

    private val sentTable = intArrayOf(0, 13, 7, 10, 14, 3, 9, 4, 1, 12, 6, 11, 15, 2, 8, 5)

    /** The 2010 checksum over the data nibbles. */
    fun sentCrc(nibbles: List<Int>): Int {
        var crc = 5
        for (n in nibbles) crc = sentTable[crc] xor n
        return sentTable[crc]
    }

    private fun sentCrcOld(nibbles: List<Int>): Int = nibbles.fold(5) { crc, n -> sentTable[crc xor n] }

    fun sent(runs: List<Run>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        // Everything is timed from falling edge to falling edge.
        val f = runs.drop(1).filter { !it.high }.map { it.start }
        var i = 0
        while (i + 9 < f.size) {
            val tick = (f[i + 1] - f[i]) / 56
            val n = (1..8).map { (f[i + it + 1] - f[i + it]) / tick - 12 }
            // A calibration pulse of 56 ticks and then a status, six data and a CRC nibble of 12 to 27.
            if (tick !in 2.4e-6..108e-6 || n.any { it < -0.45 || it > 15.45 || abs(it - it.roundToInt()) > 0.45 }) {
                i++
                continue
            }
            val v = n.map { it.roundToInt() }
            val data = v.subList(1, 7)
            out += text(f[i], f[i + 1], "sync %.1f µs".format(java.util.Locale.ROOT, tick * 1e6))
            out += text(f[i + 1], f[i + 2], "status %X".format(v[0]))
            out += text(f[i + 2], f[i + 5], "A %d".format(data[0] shl 8 or (data[1] shl 4) or data[2]))
            // The second signal comes with its nibbles the other way round.
            out += text(f[i + 5], f[i + 8], "B %d".format(data[5] shl 8 or (data[4] shl 4) or data[3]))
            val ok = v[7] == sentCrc(data) || v[7] == sentCrcOld(data)
            out += DecodedItem(f[i + 8], f[i + 9], v[7], DecodedKind.CHECKSUM, parityError = !ok)
            i += 9
        }
        return out
    }

    // ---------------------------------------------------------------- DCC (NMRA S-9.2)

    fun dcc(runs: List<Run>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        fun one(r: Run) = r.width in 46e-6..74e-6
        fun zero(r: Run) = r.width in 84e-6..12e-3
        var ones = 0
        var i = 1
        while (i < runs.size - 1) {
            if (one(runs[i])) {
                ones++
                i++
                continue
            }
            if (!zero(runs[i]) || ones < 20) {
                ones = 0
                i++
                continue
            }
            // The first zero after the preamble starts the packet; two halves make a bit.
            val bits = ArrayList<Bit>()
            var k = i
            while (k + 1 < runs.size) {
                val a = runs[k]
                val b = runs[k + 1]
                val bit = if (one(a) && one(b)) 1 else if (zero(a) && zero(b)) 0 else break
                bits += Bit(bit, a.start, b.end)
                k += 2
                if (bits.size % 9 == 1 && bits.size > 1 && bit == 1) break
            }
            ones = 0
            i = maxOf(k, i + 1)
            val n = bits.size / 9
            if (n < 3 || bits.size != 9 * n + 1 || bits.last().value != 1) continue
            val bytes = List(n) { bits.number(1 + 9 * it, 8) }
            fun span(from: Int, to: Int, s: String) = bits.span(1 + 9 * from, 8 + 9 * to, s)
            val a = bytes[0]
            val long = a in 192..231
            val head = if (long) 2 else 1
            out += span(0, head - 1, when {
                a == 255 -> "idle"
                a == 0 -> "all"
                long -> "loco ${(a and 63) shl 8 or bytes[1]}"
                a < 128 -> "loco $a"
                else -> "accessory"
            })
            if (a in 128..191) {
                val board = (a and 63) or ((bytes[1].inv() and 0x70) shl 2)
                out += span(1, n - 2, "board $board output ${bytes[1] and 7} " + if (bytes[1] and 8 != 0) "on" else "off")
            } else if (a != 255 && n - 1 > head) {
                out += span(head, n - 2, dccInstruction(bytes.subList(head, n - 1)))
            }
            val x = bytes.dropLast(1).fold(0) { p, q -> p xor q }
            out += DecodedItem(bits[1 + 9 * (n - 1)].start, bits[9 * n - 1].end, bytes.last(), DecodedKind.CHECKSUM, parityError = x != bytes.last())
        }
        return out
    }

    private fun dccInstruction(b: List<Int>): String {
        val c = b[0]
        fun functions(first: Int, bits: Int, count: Int) = (0 until count).filter { bits shr it and 1 != 0 }.joinToString(",") { "F${first + it}" }.ifEmpty { "none" }
        return when {
            c == 0x3F && b.size > 1 -> speed(b[1] and 127, b[1] and 128 != 0)
            c in 0x40..0x7F -> {
                // 28 steps: the fifth bit sits below the other four.
                val s = (c and 15 shl 1) or (c shr 4 and 1)
                val step = if (s < 2) 0 else if (s < 4) 1 else s - 2
                speed(step, c and 32 != 0)
            }
            c in 0x80..0x9F -> "functions " + listOf(if (c and 16 != 0) "F0" else "", functions(1, c, 4).takeIf { c and 15 != 0 } ?: "").filter { it.isNotEmpty() }.joinToString(",").ifEmpty { "F0–F4 off" }
            c in 0xB0..0xBF -> "F5–F8: ${functions(5, c, 4)}"
            c in 0xA0..0xAF -> "F9–F12: ${functions(9, c, 4)}"
            c == 0xDE && b.size > 1 -> "F13–F20: ${functions(13, b[1], 8)}"
            c == 0xDF && b.size > 1 -> "F21–F28: ${functions(21, b[1], 8)}"
            c == 0 -> "reset"
            else -> b.joinToString(" ") { "%02X".format(it) }
        }
    }

    private fun speed(step: Int, forward: Boolean) = if (step == 0) "stop" else if (step == 1) "speed 1 or emergency stop" else "speed $step " + if (forward) "forward" else "back"

    // ---------------------------------------------------------------- DShot

    private val dshotCommands = mapOf(0 to "stop", 1 to "beep 1", 2 to "beep 2", 3 to "beep 3", 4 to "beep 4", 5 to "beep 5", 6 to "ESC info", 7 to "direction 1", 8 to "direction 2", 9 to "3D off", 10 to "3D on", 12 to "save", 20 to "normal direction", 21 to "reversed")

    fun dshot(runs: List<Run>, inverted: Boolean): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val pulses = runs.withIndex().filter { (i, r) -> r.high != inverted && i > 0 && i < runs.size - 1 }.map { it.value }
        var i = 0
        while (i + 15 < pulses.size) {
            val p = pulses.subList(i, i + 16)
            val periods = p.zipWithNext { a, b -> b.start - a.start }
            val period = periods.average()
            if (period !in 0.7e-6..8e-6 || periods.any { abs(it - period) > 0.25 * period } || (i > 0 && p[0].start - pulses[i - 1].start < 1.8 * period)) {
                i++
                continue
            }
            val bits = p.map { Bit(if (it.width > 0.56 * period) 1 else 0, it.start, it.start + period) }
            val v = bits.number(0, 11)
            val crc = (0..2).fold(0) { a, k -> a xor bits.number(4 * k, 4) }.let { if (inverted) it.inv() and 15 else it }
            val rate = listOf(150, 300, 600, 1200).minBy { abs(1e-3 / period - it) }
            out += bits.span(0, 10, if (v < 48) dshotCommands[v] ?: "command $v" else "throttle ${v - 47} of 2000 ($rate)")
            out += bits.span(11, 11, if (bits[11].value == 1) "T" else "–")
            out += DecodedItem(bits[12].start, bits[15].end, bits.number(12, 4), DecodedKind.CHECKSUM, parityError = crc != bits.number(12, 4))
            i += 16
        }
        return out
    }

    // ---------------------------------------------------------------- SMBus

    /** I²C items with each transaction's last byte marked as the PEC where it is one. */
    fun smbus(items: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList(items)
        var bytes = ArrayList<Int>()
        for ((i, d) in items.withIndex()) {
            when (d.kind) {
                DecodedKind.START -> bytes = ArrayList()
                DecodedKind.ADDRESS -> bytes += (d.value shl 1) or if (d.read) 1 else 0
                DecodedKind.DATA -> bytes += d.value
                DecodedKind.STOP -> {
                    val last = items.getOrNull(i - 1)
                    if (last?.kind == DecodedKind.DATA && bytes.size >= 3 && SerialProtocols.crc8(bytes.dropLast(1), 0x07) == last.value) {
                        out[i - 1] = last.copy(kind = DecodedKind.CHECKSUM, note = "PEC", nack = false)
                    }
                }
                else -> Unit
            }
        }
        return out
    }

    // ---------------------------------------------------------------- clocked lines

    private fun level(v: FloatArray, t0: Double, dt: Double, thr: Float, t: Double): Int {
        val i = ((t - t0) / dt).toInt().coerceIn(0, v.size - 1)
        return if (v[i] > thr) 1 else 0
    }

    fun ps2(clock: List<Run>, data: FloatArray, t0: Double, dt: Double, thr: Float): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val falls = clock.drop(1).filter { !it.high }
        val bits = ArrayList<Bit>()
        for (f in falls) {
            if (bits.isNotEmpty() && f.start - bits.last().start > 250e-6) bits.clear()
            bits += Bit(level(data, t0, dt, thr, f.start + minOf(5e-6, f.width / 4)), f.start, f.end)
            if (bits.size == 1 && bits[0].value != 0) bits.clear() // Start bits are low.
            if (bits.size < 11) continue
            val odd = (1..9).sumOf { bits[it].value } and 1 == 1
            out += DecodedItem(bits[0].start, bits[10].end, bits.number(1, 8, lsbFirst = true), DecodedKind.DATA, parityError = !odd, framingError = bits[10].value != 1)
            bits.clear()
        }
        return out
    }

    fun swd(clock: List<Run>, data: FloatArray, t0: Double, dt: Double, thr: Float): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        // Data stands still around the rising edge; just before it, it has settled.
        val s = clock.withIndex().filter { (i, r) -> r.high && i > 0 }.map { (i, r) ->
            Bit(level(data, t0, dt, thr, r.start - minOf(dt, clock[i - 1].width / 4)), clock[i - 1].start, r.end)
        }
        var i = 0
        while (i < s.size) {
            var ones = 0
            while (i + ones < s.size && s[i + ones].value == 1) ones++
            if (ones >= 50) {
                out += s.span(i, i + ones - 1, "line reset")
                i += ones
                continue
            }
            if (i + 16 <= s.size && s.number(i, 16, lsbFirst = true) == 0xE79E) {
                out += s.span(i, i + 15, "JTAG to SWD")
                i += 16
                continue
            }
            val request = i + 12 <= s.size && s[i].value == 1 && s[i + 6].value == 0 && s[i + 7].value == 1 &&
                (1..4).sumOf { s[i + it].value } and 1 == s[i + 5].value
            val ack = if (request) s.number(i + 9, 3, lsbFirst = true) else 0
            if (!request || ack !in setOf(1, 2, 4, 7)) {
                i++
                continue
            }
            val ap = s[i + 1].value == 1
            val read = s[i + 2].value == 1
            val reg = s[i + 3].value * 4 + s[i + 4].value * 8
            val name = if (ap) mapOf(0 to "CSW", 4 to "TAR", 12 to "DRW")[reg] ?: "AP$reg"
            else if (read) mapOf(0 to "IDCODE", 4 to "CTRL/STAT", 8 to "RESEND")[reg] ?: "RDBUFF"
            else mapOf(0 to "ABORT", 4 to "CTRL/STAT", 8 to "SELECT")[reg] ?: "TARGETSEL"
            out += s.span(i, i + 7, (if (read) "read " else "write ") + name)
            out += s.span(i + 9, i + 11, mapOf(1 to "OK", 2 to "WAIT", 4 to "FAULT")[ack] ?: "no answer", bad = ack != 1)
            if (ack != 1) {
                i += 13
                continue
            }
            val from = i + if (read) 12 else 13
            if (from + 33 <= s.size) {
                val word = (s.number(from, 32, lsbFirst = true).toLong() and 0xFFFFFFFFL)
                val parity = (from until from + 32).sumOf { s[it].value } and 1
                out += s.span(from, from + 31, "%08X".format(word), bad = parity != s[from + 32].value)
            }
            i += 46
        }
        return out
    }

    fun wiegand(d0: List<Run>, d1: List<Run>): List<DecodedItem> {
        fun pulses(r: List<Run>, v: Int) = r.withIndex().filter { (i, x) -> !x.high && i > 0 && i < r.size - 1 && x.width in 5e-6..1e-3 }.map { Bit(v, it.value.start, it.value.end) }
        val all = (pulses(d0, 0) + pulses(d1, 1)).sortedBy { it.start }
        val out = ArrayList<DecodedItem>()
        var from = 0
        for (i in 1..all.size) {
            if (i < all.size && all[i].start - all[i - 1].start < 8e-3) continue
            val b = all.subList(from, i)
            from = i
            if (b.size < 4) continue
            if (b.size == 26) {
                val even = b.subList(0, 13).sumOf { it.value } and 1 == 0
                val odd = b.subList(13, 26).sumOf { it.value } and 1 == 1
                out += b.span(1, 8, "facility ${b.number(1, 8)}")
                out += b.span(9, 24, "card ${b.number(9, 16)}")
                out += b.span(25, 25, if (even && odd) "parity ok" else "parity", bad = !(even && odd))
            } else {
                out += b.span(0, b.size - 1, "${b.size} bits " + b.joinToString("") { "${it.value}" })
            }
        }
        return out
    }

    /** Edges counted four to a cycle; one item for each stretch in the same direction. */
    fun quadrature(a: List<Run>, b: List<Run>): List<DecodedItem> {
        class Edge(val t: Double, val onA: Boolean, val high: Boolean)
        val edges = (a.drop(1).map { Edge(it.start, true, it.high) } + b.drop(1).map { Edge(it.start, false, it.high) }).sortedBy { it.t }
        if (edges.isEmpty() || a.isEmpty() || b.isEmpty()) return emptyList()
        var la = a[0].high
        var lb = b[0].high
        val out = ArrayList<DecodedItem>()
        var position = 0
        var dir = 0
        var count = 0
        var start = 0.0
        var last = 0.0
        fun flush() {
            if (count == 0) return
            val rate = if (count > 1 && last > start) (count - 1) / (last - start) else null
            out += text(start, last, "${if (dir > 0) "+" else "−"}$count → $position" + (rate?.let { " (${org.openosc.core.scope.Units.format(it, "/s")})" } ?: ""))
        }
        for (e in edges) {
            if (e.onA) la = e.high else lb = e.high
            // A leads B going up: after an edge of A the two differ, after one of B they are equal.
            val d = if (e.onA == (la != lb)) 1 else -1
            if (d != dir) {
                flush()
                dir = d
                count = 0
                start = e.t
            }
            count++
            position += d
            last = e.t
        }
        flush()
        return out
    }
}
