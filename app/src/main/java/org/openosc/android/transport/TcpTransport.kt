package org.openosc.android.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openosc.core.scpi.Transport
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Raw SCPI socket of the OpenOSC Wireless Module (TCP port 5025). */
class TcpTransport private constructor(private val socket: Socket, host: String, port: Int) : Transport {
    override val description: String = "Wi-Fi $host:$port"
    private val input: InputStream = socket.getInputStream()
    private val output: OutputStream = socket.getOutputStream()

    override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        output.write(data)
        output.flush()
    }

    override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        try {
            input.read(buffer)
        } catch (e: SocketTimeoutException) {
            0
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

        suspend fun connect(host: String, port: Int = DEFAULT_PORT, timeoutMs: Int = 4000): TcpTransport = withContext(Dispatchers.IO) {
            val s = Socket()
            s.tcpNoDelay = true
            s.keepAlive = true
            s.receiveBufferSize = 256 * 1024
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = 100
            TcpTransport(s, host, port)
        }
    }
}
