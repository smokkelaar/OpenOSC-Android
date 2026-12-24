package org.openosc.core.demo

import org.openosc.core.analysis.Protocol
import org.openosc.core.analysis.SerialProtocols
import org.openosc.core.analysis.SignalProtocols

/**
 * A message of each [Protocol] as logic levels, for the demo instrument and the tests. Time
 * zero is the first edge; the message repeats every [period] seconds and idles in between.
 */
class ProtocolSignal(val period: Double, val timeScale: Double, private val ends: DoubleArray, private val a: BooleanArray, private val b: BooleanArray?) {
    val twoLines: Boolean get() = b != null

    /** Length of the message without the pause, s. */
    val length: Double get() = ends.last()

    /** Level of the first line, or of the [second], at [t]. */
    fun high(t: Double, second: Boolean = false): Boolean {
        val line = if (second) b ?: a else a
        var x = t % period
        if (x < 0) x += period
        val i = ends.binarySearch(x).let { if (it >= 0) it + 1 else -it - 1 }
        // The last entry is the idle level.
        return line[i.coerceAtMost(line.size - 1)]
    }

    private class Builder(var idleA: Boolean, var idleB: Boolean? = null) {
        val ends = ArrayList<Double>()
        val a = ArrayList<Boolean>()
        val b = ArrayList<Boolean>()
        var now = 0.0

        fun put(level: Boolean, seconds: Double, second: Boolean = true) {
            now += seconds
            ends += now
            a += level
            b += second
        }

        fun build(timeScale: Double, period: Double = 0.0): ProtocolSignal {
            val two = idleB
            return ProtocolSignal(maxOf(period, now * 1.6, 12 * timeScale), timeScale, ends.toDoubleArray(), (a + idleA).toBooleanArray(), if (two == null) null else (b + two).toBooleanArray())
        }
    }

    companion object {
        private fun uart(baud: Double, bytes: List<Int>, parity: Boolean = false, inverted: Boolean = false, stops: Int = 1, breakBits: Int = 0, timeScale: Double, period: Double = 0.0): ProtocolSignal {
            val s = Builder(!inverted)
            fun bit(v: Int, n: Int = 1) = s.put((v == 1) != inverted, n / baud)
            if (breakBits > 0) {
                bit(0, breakBits)
                bit(1, 3)
            }
            for (x in bytes) {
                bit(0)
                for (k in 0 until 8) bit(x shr k and 1)
                if (parity) bit(x.countOneBits() and 1)
                bit(1, stops)
            }
            return s.build(timeScale, period)
        }

        private fun withCrc16(b: List<Int>) = SerialProtocols.crc16Modbus(b).let { b + listOf(it and 0xFF, it shr 8) }

        /** Bits of a Manchester code; [oneIsHighFirst] is the order of the halves of a one. */
        private fun Builder.manchester(bits: List<Int>, half: Double, oneIsHighFirst: Boolean) {
            for (v in bits) {
                val first = (v == 1) == oneIsHighFirst
                put(first, half)
                put(!first, half)
            }
        }

        private fun bits(v: Int, n: Int) = List(n) { v shr (n - 1 - it) and 1 }

        fun of(p: Protocol): ProtocolSignal = when (p) {
            // The request for two registers and the answer, 4 ms later.
            Protocol.MODBUS -> uart(19200.0, withCrc16(listOf(17, 3, 4, 0x00, 0xE6, 0x01, 0xF4)), parity = true, timeScale = 1e-3)
            Protocol.DMX -> uart(250e3, listOf(0, 255, 128, 0, 64, 32), stops = 2, breakBits = 25, timeScale = 50e-6)
            Protocol.MIDI -> uart(31250.0, listOf(0x90, 60, 100, 64, 90, 0xF8), timeScale = 500e-6)
            Protocol.NMEA -> {
                val body = "GPRMC,123519,A,5205.442,N,00507.284,E,000.4,084.4,241226,,"
                val text = "$" + body + "*%02X".format(body.fold(0) { x, c -> x xor c.code }) + "\r\n"
                uart(9600.0, text.map { it.code }, timeScale = 10e-3)
            }
            Protocol.KLINE -> {
                val m = listOf(0x83, 0xF1, 0x11, 0x41, 0x0D, 0x32)
                uart(10400.0, m + (m.sum() and 0xFF), timeScale = 1e-3)
            }
            Protocol.PROFIBUS -> {
                val body = listOf(5, 2, 0x7D, 0x12, 0x34)
                uart(187500.0, listOf(0x68, 5, 5, 0x68) + body + listOf(body.sum() and 0xFF, 0x16), parity = true, timeScale = 100e-6)
            }
            Protocol.MBUS -> {
                val body = listOf(0x08, 5, 0x72, 0x78, 0x56, 0x34, 0x12, 0x2D, 0x2C, 1, 4, 0x55, 0, 0, 0, 0x0C, 0x06, 0x27)
                uart(2400.0, listOf(0x68, body.size, body.size, 0x68) + body + listOf(body.sum() and 0xFF, 0x16), parity = true, timeScale = 20e-3)
            }
            Protocol.SBUS -> uart(100e3, listOf(0x0F) + rcChannels() + listOf(0, 0), parity = true, inverted = true, stops = 2, timeScale = 500e-6)
            Protocol.CRSF -> {
                val body = listOf(0x16) + rcChannels()
                uart(420e3, listOf(0xC8, body.size + 1) + body + SerialProtocols.crc8(body, 0xD5), timeScale = 100e-6)
            }
            Protocol.DSHOT -> Builder(false).run {
                val v = (1047 shl 1)
                val crc = (v xor (v shr 4) xor (v shr 8)) and 15
                for (x in bits(v shl 4 or crc, 16)) {
                    val t = 1 / 300e3
                    put(true, t * if (x == 1) 0.75 else 0.375)
                    put(false, t * if (x == 1) 0.25 else 0.625)
                }
                build(10e-6)
            }
            // A battery's voltage, 12.345 V, with its PEC.
            Protocol.SMBUS -> i2c(listOf(0x16, 0x09), listOf(0x17, 0x39, 0x30), SerialProtocols.crc8(listOf(0x16, 0x09, 0x17, 0x39, 0x30), 0x07))
            Protocol.WS2812 -> Builder(false).run {
                for (x in bits(0x20FF00, 24) + bits(0x000080, 24)) {
                    put(true, if (x == 1) 0.8e-6 else 0.4e-6)
                    put(false, if (x == 1) 0.45e-6 else 0.85e-6)
                }
                build(10e-6)
            }
            Protocol.SENT -> Builder(true).run {
                val data = listOf(5, 7, 9, 10, 3, 6)
                for (ticks in listOf(56) + (listOf(1) + data + SignalProtocols.sentCrc(data)).map { it + 12 } + listOf(56 + 20)) {
                    put(false, 5 * 3e-6)
                    put(true, (ticks - 5) * 3e-6)
                }
                build(100e-6)
            }
            Protocol.SWD -> Builder(true, true).run {
                val word = 0x2BA01477
                // Read IDCODE, OK, the word and its parity; the lines are sampled on the rising edge.
                val s = List(52) { 1 } + listOf(0, 0) + listOf(1, 0, 1, 0, 0, 1, 0, 1) + listOf(1) + listOf(1, 0, 0) + List(32) { word shr it and 1 } + (word.countOneBits() and 1) + listOf(1, 0, 0)
                for (x in s) {
                    put(false, 0.5e-6, x == 1)
                    put(true, 0.5e-6, x == 1)
                }
                build(20e-6)
            }
            Protocol.PS2 -> Builder(true, true).run {
                val code = 0x1C // The A key.
                for (x in listOf(0) + List(8) { code shr it and 1 } + (1 - (code.countOneBits() and 1)) + 1) {
                    put(false, 40e-6, x == 1)
                    // The data line changes while the clock is high.
                    put(true, 40e-6, x == 1)
                }
                build(100e-6)
            }
            Protocol.WIEGAND -> Builder(true, true).run {
                val body = bits(17, 8) + bits(12345, 16)
                val even = body.take(12).sum() and 1
                val odd = 1 - (body.drop(12).sum() and 1)
                for (x in listOf(even) + body + odd) {
                    put(x == 1, 50e-6, x == 0)
                    put(true, 950e-6)
                }
                build(5e-3)
            }
            Protocol.QUADRATURE -> Builder(false, false).run {
                fun turn(steps: Int, forward: Boolean) = repeat(steps) {
                    val order = listOf(true to false, true to true, false to true, false to false)
                    for ((x, y) in order) if (forward) put(x, 500e-6, y) else put(y, 500e-6, x)
                }
                turn(6, true)
                turn(2, false)
                build(2e-3)
            }
            Protocol.DALI -> Builder(true).run {
                manchester(listOf(1) + bits(0x0A, 8) + bits(170, 8), 416.67e-6, oneIsHighFirst = false)
                build(2e-3)
            }
            Protocol.DCC -> Builder(false).run {
                val b = listOf(3, 0x3F, 0x80 or 42)
                val s = List(16) { 1 } + b.plus(b.reduce { x, y -> x xor y }).flatMap { listOf(0) + bits(it, 8) } + 1 + List(16) { 1 }
                for (x in s) {
                    put(true, if (x == 1) 58e-6 else 100e-6)
                    put(false, if (x == 1) 58e-6 else 100e-6)
                }
                build(1e-3)
            }
            Protocol.RC5 -> Builder(true).run {
                // Key 16, device 0. The receiver idles high; the first half bit is a space.
                val s = listOf(1, 1, 0) + bits(0, 5) + bits(16, 6)
                put(false, 889e-6)
                manchester(s.drop(1), 889e-6, oneIsHighFirst = true)
                build(5e-3)
            }
            Protocol.RC6 -> Builder(true).run {
                val half = 444.4e-6
                put(false, 6 * half)
                put(true, 2 * half)
                manchester(listOf(1, 0, 0, 0), half, oneIsHighFirst = false)
                manchester(listOf(1), 2 * half, oneIsHighFirst = false)
                manchester(bits(4, 8) + bits(12, 8), half, oneIsHighFirst = false)
                build(5e-3)
            }
        }

        /** Sixteen channels at 1500 µs, the first at 1100 and the third at 1900, packed 11 bits each. */
        private fun rcChannels(): List<Int> {
            val out = IntArray(22)
            for (ch in 0 until 16) {
                val v = when (ch) { 0 -> 351; 2 -> 1632; else -> 992 }
                for (k in 0 until 11) if (v shr k and 1 != 0) (ch * 11 + k).let { out[it / 8] = out[it / 8] or (1 shl it % 8) }
            }
            return out.toList()
        }

        /** A write of [first], a repeated start and a read of [second] with [pec], at 100 kHz. */
        private fun i2c(first: List<Int>, second: List<Int>, pec: Int): ProtocolSignal = Builder(true, true).run {
            val q = 2.5e-6
            fun bit(v: Int) {
                put(false, 2 * q, v == 1)
                put(true, 2 * q, v == 1)
            }
            fun byte(v: Int, ack: Int = 0) {
                bits(v, 8).forEach { bit(it) }
                bit(ack)
            }
            put(true, q, false)
            put(false, q, false)
            first.forEach { byte(it) }
            put(false, q, true)
            put(true, 2 * q, true)
            put(true, 2 * q, false)
            second.forEach { byte(it) }
            byte(pec, 1)
            put(false, q, false)
            put(true, 2 * q, false)
            build(100e-6)
        }
    }
}
