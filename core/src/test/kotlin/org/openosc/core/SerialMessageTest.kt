package org.openosc.core

import org.openosc.core.dsp.Analysis
import org.openosc.core.dsp.DecodedKind
import org.openosc.core.gen.SerialMessage
import org.openosc.core.gen.SerialParity
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SerialMessageTest {
    /** What a receiver reads when the generator repeats the table [times] times. */
    private fun receive(t: SerialMessage.Table, baud: Int, parity: SerialParity, inverted: Boolean, times: Int): List<Int> {
        // Oversampled, as the scope would see it, with a pause in front.
        val idle = if (inverted) -1f else 1f
        val over = 8
        val lead = t.levels.size * over / 4
        val v = FloatArray(lead + t.levels.size * times * over) { i -> if (i < lead) idle else t.levels[(i - lead) / over % t.levels.size] }
        val dt = 1 / (t.frequency * t.levels.size * over)
        val items = assertNotNull(Analysis.decodeUart(v, 0.0, dt, 0f, baud.toDouble(), 8, parity.ordinal, 1.0, inverted))
        assertTrue(items.none { it.parityError || it.framingError }, "$items")
        return items.filter { it.kind == DecodedKind.DATA }.map { it.value }
    }

    @Test
    fun `a receiver reads the message back, over and over`() {
        val text = "Hello\r\n"
        for (points in listOf(1024, 255)) for (baud in listOf(1200, 9600, 115200)) for (parity in SerialParity.entries) for (inverted in listOf(false, true)) {
            val t = assertNotNull(SerialMessage.table(text.toByteArray(), baud, points, 20, parity, inverted))
            assertTrue(t.levels.size in 20..points)
            assertTrue(t.levels.size * t.frequency <= 6.25e6)
            assertEquals((text + text + text).map { it.code }, receive(t, baud, parity, inverted, 3), "$points points, $baud baud, $parity, inverted $inverted")
        }
    }

    @Test
    fun `escapes become bytes`() {
        assertContentEquals(byteArrayOf(65, 13, 10, 9, 0, 92, 0x7F, -1), SerialMessage.bytes("A\\r\\n\\t\\0\\\\\\x7F\\xff"))
        assertContentEquals("5 Ω 🙂".toByteArray(), SerialMessage.bytes("5 Ω 🙂"))
        for (bad in listOf("\\", "\\q", "\\x", "\\x1", "\\xZZ", "\\x+1")) assertNull(SerialMessage.bytes(bad), bad)
    }

    @Test
    fun `the longest message fits and one byte more does not`() {
        for (points in listOf(1024, 255)) for (parity in SerialParity.entries) {
            val n = SerialMessage.maxBytes(points, parity)
            assertNotNull(SerialMessage.table(ByteArray(n), 9600, points, 20, parity))
            assertNull(SerialMessage.table(ByteArray(n + 1), 9600, points, 20, parity))
        }
        assertNull(SerialMessage.table(ByteArray(0), 9600, 1024))
    }
}
