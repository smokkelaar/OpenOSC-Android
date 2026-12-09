package org.openosc.core.scpi

/**
 * A byte link to the instrument: USB CDC serial, the Wireless Module's TCP socket, or
 * the built-in demo instrument.
 *
 * [read] may return 0 when nothing arrived within the transport's short poll interval, so
 * callers can stay cancellable; -1 means the link is gone.
 */
interface Transport {
    val description: String

    suspend fun write(data: ByteArray)

    suspend fun read(buffer: ByteArray): Int

    fun close()
}

class LinkClosedException(message: String) : java.io.IOException(message)
