package org.openosc.core

import org.openosc.core.analysis.BusDecoders
import org.openosc.core.analysis.DecoderConfig
import org.openosc.core.analysis.Decoding
import org.openosc.core.analysis.DisplayTrace
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BusDecodersTest {
    /**
     * Bit levels (1 = recessive/idle) as volts: [rec] and [dom] levels, a transmitter clock
     * off by [skew], edges with a short RC, and some noise.
     */
    private fun wave(bits: List<Int>, rate: Double, dt: Double, rec: Double, dom: Double, skew: Double = 0.0, noise: Double = 0.01, idleBits: Int = 12): FloatArray {
        val all = List(idleBits) { 1 } + bits + List(idleBits) { 1 }
        val bitT = 1.0 / (rate * (1 + skew))
        val n = (all.size * bitT / dt).toInt()
        val rnd = kotlin.random.Random(7)
        var y = rec
        return FloatArray(n) { i ->
            val k = ((i * dt) / bitT).toInt().coerceAtMost(all.size - 1)
            val target = if (all[k] == 1) rec else dom
            y += (target - y) * 0.5
            (y + noise * rnd.nextDouble(-1.0, 1.0)).toFloat()
        }
    }

    private fun summary(items: List<DecodedItem>) = items.joinToString(" ") { it.label() }

    @Test
    fun decodesAStandardCanFrameOnCanH() {
        val data = byteArrayOf(0x11, 0x22, 0x33, 0xAA.toByte(), 0x55, 0x00, 0xFF.toByte(), 0x80.toByte())
        val bits = BusDecoders.encodeCan(0x123, data)
        // 500 kbit/s at 10 MS/s, the transmitter 1.5 % fast; CAN-H idles at 2.5 V, dominant 3.5 V.
        val dt = 1e-7
        val v = wave(bits, 500e3, dt, 2.5, 3.5, skew = 0.015)
        val (items, rate) = Decoding.run(DecoderConfig.Can(), mapOf(1 to DisplayTrace(1, 0.0, dt, v, null)))
        assertEquals(500e3, rate)
        val s = summary(items)
        assertTrue(s.startsWith("SOF ID 123 DLC 8 11 22 33 AA 55 00 FF 80 CRC ") && s.endsWith(" ACK"), s)
        val crc = items.single { it.kind == DecodedKind.CHECKSUM }
        assertTrue(!crc.parityError && !crc.framingError, s)
        assertTrue(items.single { it.kind == DecodedKind.ACK }.nack.not())
        // The data bytes sit where they were sent: byte 0 starts after SOF + 19 header bits (+ stuff bits).
        val first = items.first { it.kind == DecodedKind.DATA }
        assertTrue(first.tStart > 31 * 1.9e-6 && first.tStart < 36 * 2e-6, "first byte at ${first.tStart}")
    }

    @Test
    fun decodesAnExtendedFrameOnAnRxPin() {
        val bits = BusDecoders.encodeCan(0x18DAF110, byteArrayOf(0x02, 0x10, 0x03), extended = true)
        // 250 kbit/s at 2 MS/s (8 samples per bit); RX pin: dominant is 0 V, recessive 3.3 V.
        val dt = 5e-7
        val v = wave(bits, 250e3, dt, 3.3, 0.0, skew = -0.01, noise = 0.05)
        val items = BusDecoders.decodeCan(v, 0.0, dt, 1.65f, 250e3, dominantHigh = false)
        val s = summary(items)
        assertTrue(s.startsWith("SOF ID 18DAF110 DLC 3 02 10 03 CRC"), s)
        assertTrue(items.none { it.parityError || it.framingError }, s)
    }

    @Test
    fun readsBackToBackFramesAndFlagsACorruptOne() {
        val a = BusDecoders.encodeCan(0x7E8, byteArrayOf(0x03, 0x41, 0x0D, 0x32))
        val b = BusDecoders.encodeCan(0x0C0, byteArrayOf(0x7F), acked = false).toMutableList()
        val good = BusDecoders.encodeCan(0x1A0, byteArrayOf())
        // Flip a data bit of b that does not touch a stuffing run: the CRC must catch it.
        val dataBit = b.indices.drop(19).first { it + 3 < b.size && b[it - 1] != b[it] && b[it + 1] != b[it] }
        b[dataBit] = 1 - b[dataBit]
        val bits = a + listOf(1, 1, 1) + b + listOf(1, 1, 1) + good
        val dt = 1e-7
        val v = wave(bits, 500e3, dt, 2.5, 3.5)
        val items = BusDecoders.decodeCan(v, 0.0, dt, 3.0f, 500e3, dominantHigh = true)
        println(summary(items))
        val ids = items.filter { it.kind == DecodedKind.ID }.map { it.value }
        assertTrue(ids.containsAll(listOf(0x7E8, 0x1A0)), summary(items))
        val crcs = items.filter { it.kind == DecodedKind.CHECKSUM }
        assertTrue(crcs.count { !it.parityError } >= 2, summary(items))
        // The corrupted frame shows up as a CRC error or a bus error, never as a clean frame.
        assertTrue(crcs.any { it.parityError } || items.any { it.kind == DecodedKind.ERROR } || ids.none { it == 0x0C0 }, summary(items))
        assertTrue(items.any { it.kind == DecodedKind.ACK && it.nack } || items.any { it.kind == DecodedKind.ERROR } || crcs.any { it.parityError }, summary(items))
    }

    @Test
    fun crcMatchesAKnownFrame() {
        // ID 0x123, DLC 1, data 0x55: CRC-15 computed with the CAN polynomial 0x4599 bit by bit.
        val raw = ArrayList<Int>()
        fun put(x: Int, n: Int) { for (k in n - 1 downTo 0) raw += (x shr k) and 1 }
        raw += 0
        put(0x123, 11); put(0, 3); put(1, 4); put(0x55, 8)
        val crc = BusDecoders.canCrc(raw)
        // Reference: running the frame plus its CRC through the register leaves zero.
        val withCrc = raw + List(15) { (crc shr (14 - it)) and 1 }
        assertEquals(0, BusDecoders.canCrc(withCrc))
    }

    private fun uart(bytes: List<Int>): List<Int> = bytes.flatMap { b -> listOf(0) + List(8) { (b shr it) and 1 } + listOf(1) }

    @Test
    fun decodesLinFrames() {
        val id = 0x10
        val pid = BusDecoders.linPid(id)
        assertEquals(0x50, pid) // P0 = 1, P1 = 0 for id 0x10
        val data = listOf(0x01, 0x02, 0x03)
        val chk = BusDecoders.linChecksum(data, pid)
        val frame = List(13) { 0 } + listOf(1) + uart(listOf(0x55, pid) + data + chk)
        val dt = 1e-6
        val v = wave(frame + List(10) { 1 } + frame, 19200.0, dt, 12.0, 0.8, skew = 0.01, noise = 0.1)
        val (items, baud) = Decoding.run(DecoderConfig.Lin(), mapOf(1 to DisplayTrace(1, 0.0, dt, v, null)))
        assertEquals(19200.0, baud)
        val s = summary(items)
        assertEquals("break SYNC ID 10 01 02 03 CHK %02X break SYNC ID 10 01 02 03 CHK %02X".format(chk, chk), s)
        assertEquals("enhanced", items.first { it.kind == DecodedKind.CHECKSUM }.note)
    }

    @Test
    fun linFlagsBadParityAndChecksum() {
        fun byte(v: Int, brk: Boolean = false) = DecodedItem(0.0, 0.0, v, DecodedKind.DATA, isBreak = brk, framingError = brk)
        val items = BusDecoders.linFromBytes(listOf(byte(0, true), byte(0x55), byte(0x10), byte(0x01), byte(0x00)))
        assertTrue(items.single { it.kind == DecodedKind.ID }.parityError)
        assertTrue(items.single { it.kind == DecodedKind.CHECKSUM }.parityError)
    }
}

class DemoBusTest {
    private fun capture(kind: String, rising: Boolean, level: Double, timeScale: Double): org.openosc.core.analysis.DecodeResult = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val engine = org.openosc.core.scope.ScopeEngine(org.openosc.core.scpi.ScpiSession(org.openosc.core.demo.DemoInstrument()), scope)
        try {
            engine.start()
            kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null } }
            engine.command("DEMO:SIG2 $kind")
            engine.setTriggerSource(2)
            engine.setTriggerSlope(rising)
            engine.setTriggerLevel(level)
            engine.setTimeScale(timeScale)
            engine.setTriggerPosition(10.0)
            kotlinx.coroutines.delay(800)
            val seq = engine.frame.value?.seq ?: 0
            val f = kotlinx.coroutines.withTimeout(5000) { engine.frame.first { it != null && it.seq > seq + 1 && it.kind == org.openosc.core.model.FrameKind.WAVE } }!!
            val t = f.trace(2)!!
            val cfg = when (kind) {
                "CAN" -> DecoderConfig.Can(channel = 2)
                "LIN" -> DecoderConfig.Lin(channel = 2)
                "UART" -> DecoderConfig.Uart(channel = 2)
                else -> {
                    val p = org.openosc.core.analysis.Protocol.valueOf(kind)
                    DecoderConfig.Custom(p, channel = if (p.secondLine != null) 1 else 2)
                }
            }
            Decoding.run(cfg, f.traces.associate { x -> x.channel to DisplayTrace(x.channel, x.t0, x.dt, x.min, x.max) })
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    @Test
    fun theDemoSendsTheOtherProtocolsToo() {
        // One of each kind of line: bytes, pulse widths and a clock with data.
        for ((p, text) in listOf("MODBUS" to "Unit 17", "WS2812" to "#FF2000", "SWD" to "2BA01477")) {
            val ts = org.openosc.core.demo.ProtocolSignal.of(org.openosc.core.analysis.Protocol.valueOf(p)).timeScale
            val s = capture(p, false, 1.65, ts).items.joinToString(" ") { it.label() }
            assertTrue(text in s, "$p: $s")
        }
    }

    @Test
    fun theDemoCanBusDecodes() {
        val (items, rate) = capture("CAN", true, 3.0, 20e-6)
        val s = items.joinToString(" ") { it.label() }
        assertEquals(500e3, rate, s)
        assertTrue(s.contains("ID 7E8 DLC 5 04 41 0C 1A F8 CRC"), s)
        assertTrue(items.none { it.parityError || it.framingError || it.kind == DecodedKind.ERROR }, s)
    }

    @Test
    fun theDemoLinBusDecodes() {
        val (items, _) = capture("LIN", false, 1.65, 500e-6)
        val s = items.joinToString(" ") { it.label() }
        assertTrue(s.contains("break SYNC ID 21 80 3C 00 11 CHK"), s)
        assertEquals("enhanced", items.first { it.kind == DecodedKind.CHECKSUM }.note, s)
    }
}
