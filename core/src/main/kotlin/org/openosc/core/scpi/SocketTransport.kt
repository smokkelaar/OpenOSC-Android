package org.openosc.core.scpi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * A raw SCPI socket on plain JVM: the firmware emulator on a PC (tools/firmware-emulator) or any
 * instrument that serves SCPI over TCP. The app's Wi-Fi link uses the same protocol.
 */
class SocketTransport private constructor(private val socket: Socket, host: String, port: Int) : Transport {
    override val description: String = "TCP $host:$port"
    private val input: InputStream = socket.getInputStream()
    private val output: OutputStream = socket.getOutputStream()

    override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        try {
            output.write(data)
            output.flush()
        } catch (e: java.io.IOException) {
            throw LinkClosedException("TCP write failed: ${e.message}")
        }
    }

    override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        try {
            input.read(buffer)
        } catch (e: SocketTimeoutException) {
            0
        } catch (e: java.io.IOException) {
            -1 // Reset by the instrument: the link is gone.
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_PORT = 5025

        suspend fun connect(host: String, port: Int = DEFAULT_PORT, timeoutMs: Int = 4000): SocketTransport = withContext(Dispatchers.IO) {
            val s = Socket()
            s.tcpNoDelay = true
            s.keepAlive = true
            s.receiveBufferSize = 256 * 1024
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = 100
            SocketTransport(s, host, port)
        }
    }
}
