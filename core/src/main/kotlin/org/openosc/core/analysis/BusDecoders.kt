package org.openosc.core.analysis

import org.openosc.core.dsp.Analysis
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind
import kotlin.math.abs

/**
 * Vehicle and industrial buses decoded on the phone: CAN (classic, standard and extended
 * identifiers) and LIN. Both run in Kotlin; a frame is at most a few hundred bits.
 */
object BusDecoders {
    val canRates = doubleArrayOf(10e3, 20e3, 33.333e3, 50e3, 83.333e3, 100e3, 125e3, 250e3, 500e3, 800e3, 1e6)
    val linRates = doubleArrayOf(2400.0, 4800.0, 9600.0, 10417.0, 19200.0)

    /** [raw] snapped to the nearest of [rates] when within 5 %. */
    fun snap(raw: Double, rates: DoubleArray): Double {
        val s = rates.minByOrNull { abs(it - raw) / it } ?: return raw
        return if (abs(s - raw) / s < 0.05) s else raw
    }

    // ---- CAN -------------------------------------------------------------------------

    /** CRC-15/CAN over [bits] (0 or 1 each). */
    fun canCrc(bits: List<Int>): Int {
        var crc = 0
        for (b in bits) {
            val next = b xor ((crc shr 14) and 1)
            crc = (crc shl 1) and 0x7FFF
            if (next != 0) crc = crc xor 0x4599
        }
        return crc
    }

    /**
     * The bits of a classic CAN frame on the wire (0 = dominant), stuffed, from SOF to the end
     * of EOF, with [acked] deciding the ACK slot. Used by the demo and the tests.
     */
    fun encodeCan(id: Int, data: ByteArray, extended: Boolean = false, rtr: Boolean = false, acked: Boolean = true): List<Int> {
        val raw = ArrayList<Int>()
        fun put(value: Int, n: Int) { for (k in n - 1 downTo 0) raw += (value shr k) and 1 }
        raw += 0 // SOF
        if (extended) {
            put(id shr 18, 11)
            put(1, 1) // SRR
            put(1, 1) // IDE
            put(id and 0x3FFFF, 18)
            put(if (rtr) 1 else 0, 1)
            put(0, 2) // r1, r0
        } else {
            put(id, 11)
            put(if (rtr) 1 else 0, 1)
            put(0, 2) // IDE, r0
        }
        val n = data.size.coerceAtMost(8)
        put(n, 4)
        if (!rtr) for (k in 0 until n) put(data[k].toInt() and 0xFF, 8)
        put(canCrc(raw), 15)
        val out = ArrayList<Int>()
        var run = 0
        var last = -1
        for (b in raw) {
            out += b
            if (b == last) run++ else { run = 1; last = b }
            if (run == 5) {
                out += 1 - b
                last = 1 - b
                run = 1
            }
        }
        out += 1 // CRC delimiter
        out += if (acked) 0 else 1
        out += 1 // ACK delimiter
        repeat(7) { out += 1 } // EOF
        return out
    }

    /**
     * CAN on one probe: CAN-H, the RX pin of a transceiver, or the math channel CH1 − CH2 for
     * CAN-H minus CAN-L. [dominantHigh] is true for CAN-H and the differential signal (a
     * dominant bit is the higher voltage) and false for CAN-L and a transceiver's RX pin.
     */
    fun decodeCan(v: FloatArray, t0: Double, dt: Double, threshold: Float, bitRate: Double, dominantHigh: Boolean): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        val bs = 1.0 / (bitRate * dt) // samples per bit
        if (v.size < 32 || !(bs >= 3.0)) return out
        val n = v.size
        // 1 = recessive, 0 = dominant
        val lv = ByteArray(n) { if ((v[it] > threshold) == dominantHigh) 0 else 1 }
        fun time(idx: Double) = t0 + idx * dt
        var i = 1
        while (i < n) {
            // SOF: a dominant edge after at least 7 recessive bit times (EOF and intermission),
            // or after a recessive start of the capture of at least 3 bits (checked by CRC).
            if (!(lv[i - 1].toInt() == 1 && lv[i].toInt() == 0)) {
                i++
                continue
            }
            var idle = 0
            var j = i - 1
            while (j >= 0 && lv[j].toInt() == 1) {
                idle++
                j--
            }
            val fromStart = j < 0
            if (idle < (if (fromStart) 3.0 else 7.0) * bs - 1) {
                i++
                continue
            }
            val frame = decodeCanFrame(lv, i, bs, ::time)
            if (frame == null) {
                i++
                continue
            }
            if (!(fromStart && idle < 7.0 * bs - 1 && frame.items.any { it.kind == DecodedKind.CHECKSUM && it.parityError })) {
                out += frame.items
            }
            i = maxOf(i + 1, frame.endIndex)
        }
        return out
    }

    private class CanFrame(val items: List<DecodedItem>, val endIndex: Int)

    private fun decodeCanFrame(lv: ByteArray, sof: Int, bs: Double, time: (Double) -> Double): CanFrame? {
        val n = lv.size
        val items = ArrayList<DecodedItem>()
        // Bit timing: every edge restarts the bit clock, and each bit is read 60 % into it.
        var ref = sof.toDouble()
        var count = 0 // bits since ref
        var prevSample = sof
        var prevBit = 0
        val starts = ArrayList<Double>() // start index of each destuffed bit
        val bits = ArrayList<Int>()
        fun nextBit(): Pair<Int, Double>? {
            var sp = ref + (count + 0.6) * bs
            if (sp >= n - 1) return null
            var e = prevSample + 1
            while (e <= sp.toInt() && lv[e].toInt() == prevBit) e++
            if (e <= sp.toInt() && count > 0) {
                ref = e.toDouble()
                count = 0
                sp = ref + 0.6 * bs
                if (sp >= n - 1) return null
            }
            val s = sp.toInt()
            val bit = lv[s].toInt()
            val start = ref + count * bs
            count++
            prevSample = s
            prevBit = bit
            return bit to start
        }
        // The first bit is SOF itself (ref is its edge).
        var run = 0
        var last = -1
        var stuffing = true
        var error: Pair<Double, String>? = null
        fun destuffed(): Int? {
            while (true) {
                val (b, st) = nextBit() ?: return null
                if (!stuffing) {
                    bits += b
                    starts += st
                    return b
                }
                if (run == 5) {
                    // A stuff bit: must be the opposite of the five before it.
                    if (b == last) {
                        error = st to (if (b == 0) "error flag" else "stuff error")
                        return null
                    }
                    last = b
                    run = 1
                    continue
                }
                if (b == last) run++ else { run = 1; last = b }
                bits += b
                starts += st
                return b
            }
        }
        fun read(k: Int): Int? {
            var x = 0
            repeat(k) { x = (x shl 1) or (destuffed() ?: return null) }
            return x
        }
        fun startOf(bit: Int) = time(starts[bit])
        fun endOf(bit: Int) = time(starts[bit] + bs)

        fun fail(): CanFrame? {
            val e = error ?: return if (items.isEmpty()) null else CanFrame(items, n)
            items += DecodedItem(time(e.first), time(e.first + bs), 0, DecodedKind.ERROR, framingError = true, note = e.second)
            return CanFrame(items, (e.first + 6 * bs).toInt().coerceAtMost(n))
        }

        if (destuffed() != 0) return null
        items += DecodedItem(startOf(0), endOf(0), 0, DecodedKind.START, note = "SOF")
        val idA = read(11) ?: return fail()
        val r1 = destuffed() ?: return fail() // RTR, or SRR for an extended frame
        val ide = destuffed() ?: return fail()
        var id = idA
        var rtr = r1 == 1
        if (ide == 1) {
            val idB = read(18) ?: return fail()
            id = (idA shl 18) or idB
            rtr = (destuffed() ?: return fail()) == 1
            destuffed() ?: return fail() // r1
        }
        val idEnd = bits.size - 1
        destuffed() ?: return fail() // r0
        items += DecodedItem(startOf(1), endOf(idEnd), id, DecodedKind.ID, read = rtr, wide = ide == 1)
        val dlcStart = bits.size
        val dlc = read(4) ?: return fail()
        items += DecodedItem(startOf(dlcStart), endOf(bits.size - 1), dlc, DecodedKind.LENGTH)
        if (!rtr) {
            repeat(dlc.coerceAtMost(8)) {
                val b0 = bits.size
                val byte = read(8) ?: return fail()
                items += DecodedItem(startOf(b0), endOf(bits.size - 1), byte, DecodedKind.DATA)
            }
        }
        val crcCalc = canCrc(bits)
        val c0 = bits.size
        val crc = read(15) ?: return fail()
        stuffing = false
        val delim = destuffed() ?: return fail()
        items += DecodedItem(startOf(c0), endOf(bits.size - 1), crc, DecodedKind.CHECKSUM, parityError = crc != crcCalc, framingError = delim != 1, note = "CRC")
        val ackAt = bits.size
        val ack = destuffed() ?: return fail()
        destuffed() // ACK delimiter
        items += DecodedItem(startOf(ackAt), endOf(ackAt), 0, DecodedKind.ACK, nack = ack != 0)
        // EOF: seven recessive bits; the next SOF search starts after them.
        val end = (starts[bits.size - 1] + 8 * bs).toInt().coerceAtMost(n)
        return CanFrame(items, end)
    }

    // ---- LIN -------------------------------------------------------------------------

    /** LIN protected identifier: the 6-bit id with its two parity bits. */
    fun linPid(id: Int): Int {
        fun b(k: Int) = (id shr k) and 1
        val p0 = b(0) xor b(1) xor b(2) xor b(4)
        val p1 = 1 - (b(1) xor b(3) xor b(4) xor b(5))
        return (id and 0x3F) or (p0 shl 6) or (p1 shl 7)
    }

    /** LIN checksum: inverted sum with carry of the data, plus the PID for the enhanced kind. */
    fun linChecksum(data: List<Int>, pid: Int?): Int {
        var sum = pid ?: 0
        for (d in data) {
            sum += d
            if (sum > 0xFF) sum -= 0xFF
        }
        return sum.inv() and 0xFF
    }

    /**
     * LIN frames from UART bytes: break, sync (0x55), protected identifier (parity checked),
     * data and the checksum (classic or enhanced, whichever matches).
     */
    fun linFromBytes(bytes: List<DecodedItem>): List<DecodedItem> {
        val out = ArrayList<DecodedItem>()
        var k = 0
        while (k < bytes.size) {
            val b = bytes[k]
            if (!b.isBreak) {
                k++
                continue
            }
            out += b.copy(kind = DecodedKind.START, note = "break", framingError = false, isBreak = false)
            k++
            if (k >= bytes.size) break
            val sync = bytes[k]
            if (sync.value != 0x55 || sync.isBreak) continue
            out += sync.copy(kind = DecodedKind.SYNC)
            k++
            if (k >= bytes.size || bytes[k].isBreak) continue
            val p = bytes[k]
            val id = p.value and 0x3F
            out += DecodedItem(p.tStart, p.tEnd, id, DecodedKind.ID, parityError = linPid(id) != p.value, note = "LIN")
            k++
            // The response: bytes up to the next break; the last one is the checksum.
            val resp = ArrayList<DecodedItem>()
            while (k < bytes.size && !bytes[k].isBreak) {
                resp += bytes[k]
                k++
            }
            if (resp.size >= 2) {
                val data = resp.dropLast(1)
                val chk = resp.last()
                val values = data.map { it.value }
                val enhanced = linChecksum(values, p.value) == chk.value
                val classic = linChecksum(values, null) == chk.value
                for (d in data) out += d.copy(kind = DecodedKind.DATA)
                out += chk.copy(kind = DecodedKind.CHECKSUM, parityError = !enhanced && !classic, note = if (enhanced) "enhanced" else if (classic) "classic" else null)
            } else {
                for (d in resp) out += d.copy(kind = DecodedKind.DATA)
            }
        }
        return out
    }

    /** LIN on one probe (the bus, idle high). Needs the native UART decoder. */
    fun decodeLin(v: FloatArray, t0: Double, dt: Double, threshold: Float, baud: Double): List<DecodedItem> {
        val bytes = Analysis.decodeUart(v, t0, dt, threshold, baud, 8, 0, 1.0, false) ?: return emptyList()
        return linFromBytes(bytes)
    }
}
