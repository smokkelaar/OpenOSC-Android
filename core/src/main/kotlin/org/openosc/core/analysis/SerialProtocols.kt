package org.openosc.core.analysis

import org.openosc.core.analysis.Protocols.check
import org.openosc.core.analysis.Protocols.text
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind
import java.util.Locale

/** Protocols on top of UART bytes, as [org.openosc.core.dsp.Analysis.decodeUart] gives them. */
internal object SerialProtocols {
    /** Bytes that follow each other without a pause of more than [gap] seconds. */
    private fun bursts(bytes: List<DecodedItem>, gap: Double): List<List<DecodedItem>> {
        val out = ArrayList<ArrayList<DecodedItem>>()
        for (b in bytes) {
            val last = out.lastOrNull()
            if (last != null && b.tStart - last.last().tEnd <= gap) last += b else out += arrayListOf(b)
        }
        return out
    }

    private fun span(b: List<DecodedItem>, from: Int, to: Int, s: String, bad: Boolean = false) = text(b[from].tStart, b[to].tEnd, s, bad)
    private fun List<DecodedItem>.u16(i: Int) = (this[i].value shl 8) or this[i + 1].value

    // ---------------------------------------------------------------- Modbus RTU

    fun crc16Modbus(bytes: List<Int>): Int {
        var crc = 0xFFFF
        for (b in bytes) {
            crc = crc xor b
            repeat(8) { crc = if (crc and 1 != 0) (crc shr 1) xor 0xA001 else crc shr 1 }
        }
        return crc
    }

    private val modbusFunctions = mapOf(
        1 to "Read coils", 2 to "Read inputs", 3 to "Read holding", 4 to "Read input regs", 5 to "Write coil", 6 to "Write register",
        7 to "Read status", 8 to "Diagnostics", 15 to "Write coils", 16 to "Write registers", 17 to "Report id", 22 to "Mask write", 23 to "Read/write regs", 43 to "Device id",
    )
    private val modbusErrors = mapOf(1 to "illegal function", 2 to "illegal address", 3 to "illegal value", 4 to "device failure", 5 to "acknowledge", 6 to "busy", 8 to "parity error", 10 to "no path", 11 to "no answer")

    fun modbus(bytes: List<DecodedItem>, char: Double): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        // Frames are 3.5 characters apart; slow slaves leave up to 1.5 inside one.
        for (f in bursts(bytes, 2.5 * char)) {
            if (f.size < 4) {
                out += f
                continue
            }
            val n = f.size
            val crc = (f[n - 1].value shl 8) or f[n - 2].value
            val ok = crc == crc16Modbus(f.dropLast(2).map { it.value })
            val fn = f[1].value
            out += span(f, 0, 0, if (f[0].value == 0) "Broadcast" else "Unit ${f[0].value}")
            out += span(f, 1, 1, (modbusFunctions[fn and 0x7F] ?: "Function ${fn and 0x7F}") + if (fn and 0x80 != 0) " refused" else "", bad = fn and 0x80 != 0)
            val last = n - 3
            when {
                fn and 0x80 != 0 -> out += span(f, 2, last, modbusErrors[f[2].value] ?: "error ${f[2].value}", bad = true)
                fn in 1..4 && n == 8 -> out += listOf(span(f, 2, 3, "from ${f.u16(2)}"), span(f, 4, 5, "count ${f.u16(4)}"))
                fn in 3..4 && f[2].value == n - 5 -> for (k in 3 until last step 2) out += span(f, k, k + 1, "${f.u16(k)}")
                fn == 5 && n == 8 -> out += listOf(span(f, 2, 3, "coil ${f.u16(2)}"), span(f, 4, 5, if (f.u16(4) == 0xFF00) "on" else "off"))
                fn == 6 && n == 8 -> out += listOf(span(f, 2, 3, "reg ${f.u16(2)}"), span(f, 4, 5, "= ${f.u16(4)}"))
                fn in 15..16 && n >= 8 -> {
                    out += listOf(span(f, 2, 3, "from ${f.u16(2)}"), span(f, 4, 5, "count ${f.u16(4)}"))
                    if (fn == 16) for (k in 7 until last step 2) out += span(f, k, k + 1, "${f.u16(k)}")
                    else out += f.subList(6, last + 1)
                }
                else -> out += f.subList(2, last + 1)
            }
            out += check(f[n - 2], crc, ok, "CRC").copy(tEnd = f[n - 1].tEnd)
        }
        return out
    }

    // ---------------------------------------------------------------- DMX512

    fun dmx(bytes: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var slot = -1 // Not in a packet that began in view.
        for (b in bytes) {
            when {
                b.isBreak -> {
                    out += b.copy(kind = DecodedKind.START, note = "break", framingError = false, isBreak = false)
                    slot = 0
                }
                slot < 0 -> out += b
                slot == 0 -> {
                    out += text(b.tStart, b.tEnd, if (b.value == 0) "Dimmer data" else "Start code %02X".format(b.value))
                    slot = 1
                }
                else -> {
                    out += text(b.tStart, b.tEnd, "$slot:${b.value}", b.framingError)
                    slot++
                }
            }
        }
        return out
    }

    // ---------------------------------------------------------------- MIDI

    private val notes = listOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
    private val midiSystem = mapOf(0xF1 to "MTC", 0xF2 to "Song position", 0xF3 to "Song select", 0xF6 to "Tune", 0xF8 to "Clock", 0xFA to "Start", 0xFB to "Continue", 0xFC to "Stop", 0xFE to "Active", 0xFF to "Reset")

    fun midi(bytes: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var status = 0
        var from = 0.0
        val data = ArrayList<Int>()
        var sysex: Double? = null
        var sysexBytes = 0
        for (b in bytes) {
            val v = b.value
            if (v >= 0xF8) { // Real-time bytes may come between any others.
                out += text(b.tStart, b.tEnd, midiSystem[v] ?: "%02X".format(v))
                continue
            }
            if (v >= 0x80) {
                sysex?.let { out += text(it, b.tEnd, "SysEx $sysexBytes bytes", v != 0xF7) }
                sysex = null
                data.clear()
                status = v
                from = b.tStart
                if (v == 0xF0) {
                    sysex = b.tStart
                    sysexBytes = 0
                    status = 0
                } else if (v == 0xF7) {
                    status = 0
                } else if (v == 0xF6) {
                    out += text(b.tStart, b.tEnd, "Tune")
                }
                continue
            }
            if (sysex != null) {
                sysexBytes++
                continue
            }
            if (status == 0) {
                out += b
                continue
            }
            if (data.isEmpty() && from.isNaN()) from = b.tStart
            data += v
            val need = when {
                status >= 0xF0 -> if (status == 0xF2) 2 else 1
                status shr 4 == 0xC || status shr 4 == 0xD -> 1
                else -> 2
            }
            if (data.size < need) continue
            val ch = (status and 0xF) + 1
            val a = data[0]
            val c = data.getOrElse(1) { 0 }
            fun note() = notes[a % 12] + (a / 12 - 1)
            out += text(
                from, b.tEnd,
                when (status shr 4) {
                    0x8 -> "Off ${note()} ch$ch"
                    0x9 -> if (c == 0) "Off ${note()} ch$ch" else "On ${note()} v$c ch$ch"
                    0xA -> "Pressure ${note()} $c ch$ch"
                    0xB -> "CC$a=$c ch$ch"
                    0xC -> "Program ${a + 1} ch$ch"
                    0xD -> "Pressure $a ch$ch"
                    0xE -> "Bend ${(c shl 7 or a) - 8192} ch$ch"
                    else -> "${midiSystem[status]} ${if (need == 2) c shl 7 or a else a}"
                },
            )
            data.clear()
            from = Double.NaN // Running status: the next message starts at its first data byte.
            if (status >= 0xF0) status = 0
        }
        return out
    }

    // ---------------------------------------------------------------- NMEA 0183

    fun nmea(bytes: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var i = 0
        while (i < bytes.size) {
            if (bytes[i].value != '$'.code && bytes[i].value != '!'.code) {
                i++
                continue
            }
            var e = i + 1
            while (e < bytes.size && bytes[e].value !in listOf(10, 13, '$'.code) && e - i < 100) e++
            val s = String(CharArray(e - i) { bytes[i + it].value.toChar() })
            val star = s.lastIndexOf('*')
            val given = if (star > 0) s.substring(star + 1).take(2).toIntOrNull(16) else null
            val body = if (star > 0) s.substring(1, star) else s.substring(1)
            val sum = body.fold(0) { a, c -> a xor c.code }
            out += span(bytes, i, if (star > 0) i + star - 1 else e - 1, nmeaText(s[0] + body))
            if (star > 0 && given != null) out += check(bytes[i + star], given, given == sum).copy(tEnd = bytes[e - 1].tEnd)
            i = e
        }
        return out
    }

    /** The sentence, with time and position spelled out where the type has them. */
    fun nmeaText(s: String): String {
        val f = s.split(',')
        fun time(k: Int) = f.getOrNull(k)?.takeIf { it.length >= 6 }?.let { "${it.substring(0, 2)}:${it.substring(2, 4)}:${it.substring(4, 6)}" }
        fun angle(k: Int): String? {
            val t = f.getOrNull(k) ?: return null
            val dot = t.indexOf('.')
            if (dot < 3) return null
            val deg = t.substring(0, dot - 2).toIntOrNull() ?: return null
            val min = t.substring(dot - 2).toDoubleOrNull() ?: return null
            return String.format(Locale.ROOT, "%.5f°%s", deg + min / 60, f.getOrNull(k + 1) ?: "")
        }
        val parts = when (f[0].takeLast(3)) {
            "RMC" -> listOf(time(1), if (f.getOrNull(2) == "A") "fix" else "no fix", angle(3), angle(5), f.getOrNull(7)?.takeIf { it.isNotEmpty() }?.let { "$it kn" })
            "GGA" -> listOf(time(1), angle(2), angle(4), f.getOrNull(7)?.takeIf { it.isNotEmpty() }?.let { "${it.toIntOrNull() ?: it} satellites" }, f.getOrNull(9)?.takeIf { it.isNotEmpty() }?.let { "$it m" })
            "GLL" -> listOf(angle(1), angle(3), time(5))
            else -> return s
        }
        return (listOf(f[0]) + parts.filterNotNull()).joinToString(" ")
    }

    // ---------------------------------------------------------------- K-Line, ISO 14230 (KWP2000)

    private val kwpServices = mapOf(
        0x10 to "Start session", 0x11 to "Reset", 0x14 to "Clear codes", 0x18 to "Read codes", 0x1A to "Read ECU id", 0x21 to "Read local id", 0x22 to "Read id",
        0x27 to "Security access", 0x30 to "I/O control", 0x31 to "Start routine", 0x3B to "Write local id", 0x3E to "Tester present", 0x81 to "Start communication", 0x82 to "Stop communication",
        0x01 to "Live data", 0x02 to "Freeze frame", 0x03 to "Stored codes", 0x04 to "Clear codes", 0x09 to "Vehicle info",
    )

    fun kline(bytes: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var i = 0
        while (i < bytes.size) {
            // Try the message that starts here; a wrong checksum moves one byte on.
            val m = kwpMessage(bytes, i)
            if (m == null) {
                out += bytes[i]
                i++
            } else {
                out += m.first
                i = m.second
            }
        }
        return out
    }

    private fun kwpMessage(b: List<DecodedItem>, at: Int): Pair<List<DecodedItem>, Int>? {
        val fmt = b[at].value
        val iso9141 = fmt == 0x68 || fmt == 0x48
        val addressed = fmt and 0xC0 != 0
        var head = if (addressed) 3 else 1
        var len = fmt and 0x3F
        if (iso9141) {
            // ISO 9141-2 (68 6A F1 …, 48 6B …): no length, the message ends at a pause.
            var e = at
            while (e + 1 < b.size && b[e + 1].tStart - b[e].tEnd < 15e-3) e++
            len = e - at - 3
        } else if (len == 0) {
            len = b.getOrNull(at + head)?.value ?: return null
            head++
        }
        val end = at + head + len
        if (len < 1 || end >= b.size) return null
        if ((at until end).sumOf { b[it].value } and 0xFF != b[end].value) return null
        val out = ArrayList<DecodedItem>()
        out += if (addressed) span(b, at, at + 2, "%02X→%02X".format(b[at + 2].value, b[at + 1].value)) else span(b, at, at, "fmt %02X".format(fmt))
        val s = b[at + head]
        if (s.value == 0x7F && len >= 3) {
            out += span(b, at + head, at + head + 1, "refused: " + (kwpServices[b[at + head + 1].value] ?: "%02X".format(b[at + head + 1].value)), bad = true)
            out += b.subList(at + head + 2, end)
        } else {
            val name = kwpServices[s.value]
            val reply = kwpServices[s.value - 0x40]
            out += text(s.tStart, s.tEnd, name ?: reply?.let { "$it: reply" } ?: "%02X".format(s.value))
            out += b.subList(at + head + 1, end)
        }
        out += check(b[end], b[end].value, true)
        return out to end + 1
    }

    // ---------------------------------------------------------------- PROFIBUS-DP

    private val dpRequests = mapOf(0x3 to "SDA low", 0x4 to "SDN low", 0x5 to "SDA high", 0x6 to "SDN high", 0x9 to "FDL status", 0xC to "SRD low", 0xD to "SRD high", 0xE to "Ident", 0xF to "LSAP status")
    private val dpReplies = mapOf(0x0 to "OK", 0x1 to "user error", 0x2 to "no resource", 0x3 to "SAP off", 0x8 to "data low", 0x9 to "no data", 0xA to "data high", 0xC to "data low, no resource", 0xD to "data high, no resource")

    fun profibus(b: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var i = 0
        while (i < b.size) {
            fun has(n: Int) = i + n <= b.size
            val sd = b[i].value
            when {
                sd == 0xE5 -> {
                    out += span(b, i, i, "Short ack")
                    i++
                }
                sd == 0xDC && has(3) -> {
                    out += span(b, i, i + 2, "Token ${b[i + 2].value and 0x7F}→${b[i + 1].value and 0x7F}")
                    i += 3
                }
                sd == 0x10 && has(6) && b[i + 5].value == 0x16 -> {
                    out += span(b, i, i, "SD1")
                    dpBody(out, b, i + 1, 3)
                    i += 6
                }
                sd == 0xA2 && has(14) && b[i + 13].value == 0x16 -> {
                    out += span(b, i, i, "SD3")
                    dpBody(out, b, i + 1, 11)
                    i += 14
                }
                sd == 0x68 && has(6) && b[i + 3].value == 0x68 && b[i + 1].value == b[i + 2].value && b[i + 1].value >= 4 && has(b[i + 1].value + 6) -> {
                    val len = b[i + 1].value
                    out += span(b, i, i + 3, "SD2 $len bytes")
                    dpBody(out, b, i + 4, len)
                    i += len + 6
                }
                else -> {
                    out += b[i]
                    i++
                }
            }
        }
        return out
    }

    /** DA, SA, FC and the data unit from [at], [len] bytes, followed by the FCS and ED. */
    private fun dpBody(out: ArrayList<DecodedItem>, b: List<DecodedItem>, at: Int, len: Int) {
        val fc = b[at + 2].value
        out += span(b, at, at + 1, "${b[at + 1].value and 0x7F}→${(b[at].value and 0x7F).let { if (it == 127) "all" else "$it" }}")
        out += span(b, at + 2, at + 2, if (fc and 0x40 != 0) dpRequests[fc and 0xF] ?: "FC %02X".format(fc) else dpReplies[fc and 0xF] ?: "FC %02X".format(fc))
        for (k in at + 3 until at + len) out += b[k]
        val sum = (at until at + len).sumOf { b[it].value } and 0xFF
        out += check(b[at + len], b[at + len].value, b[at + len].value == sum)
    }

    // ---------------------------------------------------------------- M-Bus (EN 13757)

    private val media = mapOf(0 to "other", 1 to "oil", 2 to "electricity", 3 to "gas", 4 to "heat", 6 to "warm water", 7 to "water", 8 to "heat cost", 0xC to "heat (flow)", 0x15 to "hot water", 0x16 to "cold water")

    fun mbus(b: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var i = 0
        while (i < b.size) {
            fun has(n: Int) = i + n <= b.size
            when {
                b[i].value == 0xE5 -> {
                    out += span(b, i, i, "Ack")
                    i++
                }
                b[i].value == 0x10 && has(5) && b[i + 4].value == 0x16 -> {
                    val c = b[i + 1].value
                    out += span(b, i, i + 1, if (c == 0x40) "Reset" else if (c and 0xF == 0xB) "Request data" else "Short %02X".format(c))
                    out += span(b, i + 2, i + 2, "address ${b[i + 2].value}")
                    out += check(b[i + 3], b[i + 3].value, (c + b[i + 2].value) and 0xFF == b[i + 3].value)
                    i += 5
                }
                b[i].value == 0x68 && has(6) && b[i + 3].value == 0x68 && b[i + 1].value == b[i + 2].value && has(b[i + 1].value + 6) -> {
                    val len = b[i + 1].value
                    val at = i + 4
                    val end = at + len
                    out += span(b, i, at, if (b[at].value and 0x40 != 0) "Command $len bytes" else "Reply $len bytes")
                    if (len >= 3) {
                        out += span(b, at + 1, at + 1, "address ${b[at + 1].value}")
                        var k = at + 3
                        if (b[at + 2].value == 0x72 && len >= 15) {
                            val id = (3 downTo 0).joinToString("") { "%02X".format(b[k + it].value) }
                            val m = b[k + 4].value or (b[k + 5].value shl 8)
                            val maker = listOf(10, 5, 0).map { ((m shr it) and 31) + 64 }.joinToString("") { it.toChar().toString() }
                            out += span(b, k, k + 3, "meter $id")
                            out += span(b, k + 4, k + 7, "$maker ${media[b[k + 7].value] ?: "medium %02X".format(b[k + 7].value)}")
                            k += 12
                        } else {
                            out += span(b, at + 2, at + 2, "CI %02X".format(b[at + 2].value))
                        }
                        for (d in k until end) out += b[d]
                    }
                    out += check(b[end], b[end].value, (at until end).sumOf { b[it].value } and 0xFF == b[end].value)
                    i = end + 2
                }
                else -> {
                    out += b[i]
                    i++
                }
            }
        }
        return out
    }

    // ---------------------------------------------------------------- radio control receivers

    /** 16 channels of 11 bits, least significant first, from byte [at]. */
    private fun channels11(b: List<DecodedItem>, at: Int): List<Int> = List(16) { ch ->
        var v = 0
        for (k in 0 until 11) {
            val bit = ch * 11 + k
            v = v or (((b[at + bit / 8].value shr (bit % 8)) and 1) shl k)
        }
        v
    }

    /** Each channel in the servo pulse it stands for, µs: 172 is 988 and 1811 is 2012. */
    private fun channelItems(b: List<DecodedItem>, at: Int): List<DecodedItem> {
        val t0 = b[at].tStart
        val step = (b[at + 21].tEnd - t0) / 16
        return channels11(b, at).mapIndexed { k, v -> text(t0 + k * step, t0 + (k + 1) * step, "${k + 1}:${Math.round(988 + (v - 172) * 0.62477)}") }
    }

    fun sbus(b: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var i = 0
        while (i < b.size) {
            if (b[i].value == 0x0F && i + 25 <= b.size && b[i + 24].value and 0x0F in setOf(0, 4)) {
                val flags = b[i + 23].value
                out += span(b, i, i, "S.BUS")
                out += channelItems(b, i + 1)
                val words = listOfNotNull("17 on".takeIf { flags and 1 != 0 }, "18 on".takeIf { flags and 2 != 0 }, "frame lost".takeIf { flags and 4 != 0 }, "failsafe".takeIf { flags and 8 != 0 })
                out += span(b, i + 23, i + 23, words.joinToString(", ").ifEmpty { "ok" }, bad = flags and 12 != 0)
                i += 25
            } else {
                out += b[i]
                i++
            }
        }
        return out
    }

    fun crc8(bytes: List<Int>, poly: Int): Int {
        var crc = 0
        for (b in bytes) {
            crc = crc xor b
            repeat(8) { crc = if (crc and 0x80 != 0) (crc shl 1 xor poly) and 0xFF else (crc shl 1) and 0xFF }
        }
        return crc
    }

    private val crsfTypes = mapOf(0x02 to "GPS", 0x07 to "Vario", 0x08 to "Battery", 0x09 to "Altitude", 0x14 to "Link", 0x16 to "Channels", 0x1E to "Attitude", 0x21 to "Flight mode", 0x28 to "Ping", 0x29 to "Device info", 0x2B to "Setting", 0x2C to "Read setting", 0x2D to "Write setting", 0x32 to "Command", 0x3A to "Radio sync")

    fun crsf(bytes: List<DecodedItem>, char: Double): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        for (b in bursts(bytes, 20 * char)) {
            var i = 0
            while (i < b.size) {
                val len = b.getOrNull(i + 1)?.value ?: 0
                val end = i + 1 + len
                if (b[i].value !in setOf(0xC8, 0xEE, 0xEA, 0xEC) || len !in 2..62 || end >= b.size) {
                    out += b[i]
                    i++
                    continue
                }
                val type = b[i + 2].value
                val from = i + 3
                fun s16(k: Int) = b.u16(from + k).toShort().toInt()
                out += span(b, i, i + 2, crsfTypes[type] ?: "type %02X".format(type))
                when {
                    type == 0x16 && len == 24 -> out += channelItems(b, from)
                    type == 0x14 && len >= 12 -> out += span(b, from, end - 1, "RSSI −${b[from].value} dBm, quality ${b[from + 2].value} %, SNR ${b[from + 3].value.toByte()} dB")
                    type == 0x08 && len == 10 -> out += span(
                        b, from, end - 1,
                        String.format(Locale.ROOT, "%.1f V %.1f A %d mAh %d %%", b.u16(from) / 10.0, b.u16(from + 2) / 10.0, (b[from + 4].value shl 16) or b.u16(from + 5), b[from + 7].value),
                    )
                    type == 0x1E && len == 8 -> out += span(b, from, end - 1, listOf("pitch", "roll", "yaw").mapIndexed { k, n -> "$n ${Math.round(Math.toDegrees(s16(2 * k) / 10000.0))}°" }.joinToString(" "))
                    else -> out += b.subList(from, end)
                }
                out += check(b[end], b[end].value, crc8((i + 2 until end).map { b[it].value }, 0xD5) == b[end].value)
                i = end + 1
            }
        }
        return out
    }
}
