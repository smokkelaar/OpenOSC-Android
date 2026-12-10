package org.openosc.core.scpi

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

/** One reply from the instrument: a text line or an IEEE 488.2 definite-length block. */
sealed class Reply {
    data class Text(val line: String) : Reply()

    class Block(val data: ByteArray) : Reply()
}

/**
 * Buffered reader over a [Transport] that splits the byte stream into replies.
 *
 * Text replies end in LF (a CR before it is dropped). A block starts with `#`, one digit
 * giving the number of length digits, the length, the payload, and a trailing LF that is
 * outside the declared length.
 */
class ReplyReader(private val transport: Transport) {
    private var buf = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0
    private val chunk = ByteArray(64 * 1024)

    /** Drops anything buffered (after a timeout, before a resync). */
    fun discardBuffered() {
        start = 0
        end = 0
    }

    val buffered: Int get() = end - start

    private suspend fun fill() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = transport.read(chunk)
            if (n < 0) throw LinkClosedException("link closed")
            if (n == 0) {
                yield()
                continue
            }
            if (end + n > buf.size) {
                val live = end - start
                if (live + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, live + n))
                System.arraycopy(buf, start, buf, 0, live)
                start = 0
                end = live
            }
            System.arraycopy(chunk, 0, buf, end, n)
            end += n
            return
        }
    }

    private suspend fun peekByte(): Int {
        while (start >= end) fill()
        return buf[start].toInt() and 0xFF
    }

    suspend fun readLine(): String {
        var scanFrom = start
        while (true) {
            for (i in scanFrom until end) {
                if (buf[i] == '\n'.code.toByte()) {
                    var stop = i
                    if (stop > start && buf[stop - 1] == '\r'.code.toByte()) stop--
                    val line = String(buf, start, stop - start, Charsets.ISO_8859_1)
                    start = i + 1
                    return line
                }
            }
            val offset = end - start
            fill()
            scanFrom = start + offset
        }
    }

    /** Reads the next reply. Leading blank lines are skipped. */
    suspend fun readReply(): Reply {
        while (true) {
            val b = peekByte()
            if (b == '\n'.code || b == '\r'.code) {
                start++
                continue
            }
            if (b != '#'.code) return Reply.Text(readLine())
            return Reply.Block(readBlockBody())
        }
    }

    private suspend fun need(count: Int) {
        while (end - start < count) fill()
    }

    private suspend fun readBlockBody(): ByteArray {
        need(2)
        val digits = buf[start + 1].toInt() - '0'.code
        if (digits !in 1..9) {
            // Indefinite (#0) blocks are not used by OpenOSC: read up to LF.
            start += 2
            return readLine().toByteArray(Charsets.ISO_8859_1)
        }
        need(2 + digits)
        var length = 0L
        for (k in 0 until digits) {
            val d = buf[start + 2 + k].toInt() - '0'.code
            if (d !in 0..9) throw IllegalStateException("bad block length")
            length = length * 10 + d
        }
        if (length > 64L * 1024 * 1024) throw IllegalStateException("block too large: $length")
        start += 2 + digits
        val out = ByteArray(length.toInt())
        var got = 0
        while (got < out.size) {
            if (start >= end) fill()
            val n = minOf(out.size - got, end - start)
            System.arraycopy(buf, start, out, got, n)
            start += n
            got += n
        }
        // The trailing LF outside the declared length stays buffered: readReply() skips it
        // before the next reply, so a missing terminator never blocks this read.
        return out
    }
}
