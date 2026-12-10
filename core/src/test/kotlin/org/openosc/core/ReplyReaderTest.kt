package org.openosc.core

import kotlinx.coroutines.runBlocking
import org.openosc.core.scpi.Reply
import org.openosc.core.scpi.ReplyReader
import org.openosc.core.scpi.Transport
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Feeds fixed bytes in small chunks to exercise buffer boundaries. */
class ChunkTransport(data: ByteArray, private val chunk: Int) : Transport {
    private val bytes = data
    private var at = 0
    override val description = "test"
    override suspend fun write(data: ByteArray) {}
    override suspend fun read(buffer: ByteArray): Int {
        if (at >= bytes.size) return -1
        val n = minOf(chunk, buffer.size, bytes.size - at)
        System.arraycopy(bytes, at, buffer, 0, n)
        at += n
        return n
    }
    override fun close() {}
}

class ReplyReaderTest {
    private fun block(payload: ByteArray): ByteArray =
        "#9${payload.size.toString().padStart(9, '0')}".toByteArray() + payload + "\n".toByteArray()

    @Test
    fun linesAndBlocks() = runBlocking {
        val payload = ByteArray(1000) { (it * 7).toByte() } // contains LF and '#' bytes
        val data = "OpenOSC,ZT703S\r\n".toByteArray() + block(payload) + "NAN\n".toByteArray() + "#15hello\n".toByteArray()
        for (chunk in listOf(1, 3, 64, 4096)) {
            val r = ReplyReader(ChunkTransport(data, chunk))
            assertEquals(Reply.Text("OpenOSC,ZT703S"), r.readReply())
            val b = r.readReply()
            assertIs<Reply.Block>(b)
            assertContentEquals(payload, b.data)
            assertEquals(Reply.Text("NAN"), r.readReply())
            val h = r.readReply()
            assertIs<Reply.Block>(h)
            assertEquals("hello", String(h.data))
        }
    }
}
