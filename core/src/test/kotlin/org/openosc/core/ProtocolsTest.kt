package org.openosc.core

import org.openosc.core.analysis.DecodeResult
import org.openosc.core.analysis.DecoderConfig
import org.openosc.core.analysis.DisplayTrace
import org.openosc.core.analysis.Protocol
import org.openosc.core.analysis.Protocols
import org.openosc.core.analysis.SerialProtocols
import org.openosc.core.demo.ProtocolSignal
import org.openosc.core.dsp.DecodedItem
import org.openosc.core.dsp.DecodedKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolsTest {
    /** The signal as the scope takes it: edges with an RC, noise, and a clock [skew] off. */
    private fun decode(p: Protocol, skew: Double = 0.0, invert: Boolean = false, points: Int = 8192, volts: Float = 3.3f): DecodeResult {
        val s = ProtocolSignal.of(p)
        val dt = 10 * s.timeScale / points
        val rnd = kotlin.random.Random(p.ordinal)
        fun line(second: Boolean): DisplayTrace {
            var y = if (s.high(-1e-9, second) != invert) volts else 0f
            val v = FloatArray(points) { i ->
                val target = if (s.high((i - points / 10) * dt * (1 + skew), second) != invert) volts else 0f
                y += (target - y) * 0.6f
                y + volts * 0.01f * rnd.nextDouble(-1.0, 1.0).toFloat()
            }
            return DisplayTrace(if (second) 2 else 1, -points / 10 * dt, dt, v, null)
        }
        val traces = if (s.twoLines) mapOf(1 to line(false), 2 to line(true)) else mapOf(1 to line(false))
        return Protocols.run(DecoderConfig.Custom(p, invert = invert), traces)
    }

    private val DecodeResult.text get() = items.joinToString(" | ") { it.label() }

    private fun expect(p: Protocol, vararg parts: String) {
        // A clock 1 % off either way is common for a chip's own oscillator.
        for (skew in listOf(0.0, 0.01, -0.01)) {
            val r = decode(p, skew)
            var at = 0
            for (part in parts) {
                val k = r.text.indexOf(part, at)
                assertTrue(k >= 0, "$p at $skew: no '$part' in ${r.text}")
                at = k + part.length
            }
            assertTrue(r.items.none { it.parityError || it.framingError }, "$p at $skew: ${r.text}")
            assertNull(r.note, "$p")
            assertTrue(r.items.zipWithNext().all { (a, b) -> a.tEnd <= b.tStart + 0.05 * (b.tEnd - a.tStart) }, "$p: items overlap")
        }
    }

    @Test
    fun modbus() = expect(Protocol.MODBUS, "Unit 17", "Read holding", "230", "500", "CRC")

    @Test
    fun dmx() = expect(Protocol.DMX, "break", "Dimmer data", "1:255", "2:128", "3:0", "4:64", "5:32")

    @Test
    fun midi() = expect(Protocol.MIDI, "On C4 v100 ch1", "On E4 v90 ch1", "Clock")

    @Test
    fun nmea() = expect(Protocol.NMEA, "\$GPRMC 12:35:19 fix 52.09070°N 5.12140°E 000.4 kn", "CHK")

    @Test
    fun kline() = expect(Protocol.KLINE, "11→F1", "Live data: reply", "0D", "32", "CHK")

    @Test
    fun profibus() = expect(Protocol.PROFIBUS, "SD2 5 bytes", "2→5", "SRD high", "12", "34", "CHK")

    @Test
    fun mbus() = expect(Protocol.MBUS, "Reply 18 bytes", "address 5", "meter 12345678", "KAM heat", "0C", "CHK")

    @Test
    fun sbus() = expect(Protocol.SBUS, "S.BUS", "1:1100", "2:1500", "3:1900", "16:1500", "ok")

    @Test
    fun crsf() = expect(Protocol.CRSF, "Channels", "1:1100", "3:1900", "CHK")

    @Test
    fun dshot() = expect(Protocol.DSHOT, "throttle 1000 of 2000 (300)", "–", "CHK")

    @Test
    fun smbus() = expect(Protocol.SMBUS, "S", "@0B W", "09", "Sr", "@0B R", "39", "30", "PEC")

    @Test
    fun ws2812() = expect(Protocol.WS2812, "1 #FF2000", "2 #000080")

    @Test
    fun sent() = expect(Protocol.SENT, "sync 3.0 µs", "status 1", "A 1401", "B 1594", "CHK")

    @Test
    fun swd() = expect(Protocol.SWD, "line reset", "read IDCODE", "OK", "2BA01477")

    @Test
    fun ps2() = expect(Protocol.PS2, "1C")

    @Test
    fun wiegand() = expect(Protocol.WIEGAND, "facility 17", "card 12345", "parity ok")

    @Test
    fun quadrature() = expect(Protocol.QUADRATURE, "+24 → 24", "−8 → 16")

    @Test
    fun dali() = expect(Protocol.DALI, "lamp 5", "level 170")

    @Test
    fun dcc() = expect(Protocol.DCC, "loco 3", "speed 42 forward", "CHK")

    @Test
    fun rc5() = expect(Protocol.RC5, "toggle 0", "device 0", "key 16 (volume +)")

    @Test
    fun rc6() = expect(Protocol.RC6, "RC-6", "mode 0", "toggle 1", "device 4", "key 12 (standby)")

    @Test
    fun theOtherPolarity() {
        for (p in Protocol.entries.filter { it.invertLabel != null }) {
            if (p == Protocol.DSHOT) continue // Its checksum is inverted too.
            assertEquals(decode(p).text, decode(p, invert = true).text, "$p")
        }
    }

    @Test
    fun aCoarseTimeBaseIsNamed() {
        val r = decode(Protocol.WS2812, points = 300)
        assertTrue(assertNotNull(r.note).startsWith("Only 0.9 samples"), r.note)
        assertEquals("Turn CH2 on", Protocols.run(DecoderConfig.Custom(Protocol.SWD), mapOf(1 to DisplayTrace(1, 0.0, 1e-6, FloatArray(10), null))).note)
    }

    @Test
    fun noiseAloneDecodesToNothingMuch() {
        val rnd = kotlin.random.Random(3)
        val v = FloatArray(4000) { rnd.nextDouble(-0.02, 0.02).toFloat() }
        for (p in Protocol.entries) {
            val t = DisplayTrace(1, 0.0, 1e-6, v, null)
            // It must end and not throw; checksums must not pass by the dozen.
            val r = Protocols.run(DecoderConfig.Custom(p), mapOf(1 to t, 2 to t))
            assertTrue(r.items.count { it.kind == DecodedKind.CHECKSUM && !it.parityError } < 5, "$p: ${r.text}")
        }
    }

    private fun bytes(vararg v: Int) = v.mapIndexed { i, x -> DecodedItem(i * 1e-3, (i + 0.95) * 1e-3, x, DecodedKind.DATA) }
    private fun labels(items: List<DecodedItem>) = items.joinToString(" | ") { it.label() }

    @Test
    fun modbusRequestsAndRefusals() {
        fun frame(vararg v: Int) = SerialProtocols.crc16Modbus(v.toList()).let { bytes(*v, it and 255, it shr 8) }
        assertEquals(0x0A84, SerialProtocols.crc16Modbus(listOf(1, 3, 0, 0, 0, 1))) // On the wire 84 0A, as in the guides.
        assertTrue("Read input regs | from 8 | count 2 | CRC" in labels(SerialProtocols.modbus(frame(1, 4, 0, 8, 0, 2), 1e-3)))
        assertTrue("Write coil | coil 172 | on" in labels(SerialProtocols.modbus(frame(1, 5, 0, 172, 0xFF, 0), 1e-3)))
        assertTrue("Write register | reg 1 | = 3" in labels(SerialProtocols.modbus(frame(1, 6, 0, 1, 0, 3), 1e-3)))
        assertTrue("Read holding refused ! | illegal address !" in labels(SerialProtocols.modbus(frame(1, 0x83, 2), 1e-3)))
        val broken = SerialProtocols.modbus(bytes(1, 4, 0, 8, 0, 2, 0, 0), 1e-3)
        assertTrue(broken.last().parityError)
    }

    @Test
    fun midiMessages() {
        val s = labels(SerialProtocols.midi(bytes(0xB0, 7, 127, 0xC1, 4, 0xE0, 0, 64, 0x90, 69, 0, 0xF0, 1, 2, 3, 0xF7)))
        assertEquals("CC7=127 ch1 | Program 5 ch2 | Bend 0 ch1 | Off A4 ch1 | SysEx 3 bytes", s)
    }

    @Test
    fun nmeaPositions() {
        assertEquals("\$GNGGA 12:35:19 48.11730°N 11.51667°E 8 satellites 545.4 m", SerialProtocols.nmeaText("\$GNGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,"))
        assertEquals("\$GPGSV,3,1", SerialProtocols.nmeaText("\$GPGSV,3,1"))
    }
}
