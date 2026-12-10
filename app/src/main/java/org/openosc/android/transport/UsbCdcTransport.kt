package org.openosc.android.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openosc.core.scpi.LinkClosedException
import org.openosc.core.scpi.Transport
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * SCPI over the instrument's USB CDC-ACM interface ("SCPI serial"), using the Android USB
 * host API directly: no driver library. The composite device also has a USBTMC interface,
 * which is left alone.
 */
class UsbCdcTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val control: UsbInterface?,
    private val data: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    device: UsbDevice,
) : Transport {
    override val description: String = "USB ${device.productName ?: "OpenOSC"}"

    @Volatile
    private var closed = false
    private val readLock = Any()
    private val writeLock = Any()

    override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        synchronized(writeLock) {
            var off = 0
            while (off < data.size) {
                if (closed) throw LinkClosedException("USB closed")
                val n = minOf(data.size - off, 16 * 1024)
                val chunk = if (off == 0 && n == data.size) data else data.copyOfRange(off, off + n)
                val sent = connection.bulkTransfer(outEp, chunk, chunk.size, 2000)
                if (sent < 0) {
                    if (closed) throw LinkClosedException("USB closed")
                    throw IOException("USB write failed: the meter took no data for 2 s or left the USB bus (did it restart?)")
                }
                off += sent
            }
        }
    }

    // Reads go through queued UsbRequests, not bulkTransfer(): a bulkTransfer that times out
    // after part of a large reply has arrived returns -1 and the bytes already received are
    // lost, which shifted block framing (binary waveform data read as text) on a real meter.
    // Queued requests stay pending across a timed-out wait, so no byte is ever dropped.
    private val inRequests = ArrayList<UsbRequest>()
    private var pending: ByteBuffer? = null

    private fun startReads() {
        repeat(IN_REQUESTS) {
            val r = UsbRequest()
            if (!r.initialize(connection, inEp)) throw IOException("Cannot set up USB reads")
            val b = ByteBuffer.allocate(IN_REQUEST_BYTES)
            r.clientData = b
            if (!r.queue(b)) throw IOException("Cannot queue a USB read")
            inRequests += r
        }
    }

    override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        if (closed) return@withContext -1
        synchronized(readLock) {
            pending?.let { p ->
                val n = minOf(buffer.size, p.remaining())
                p.get(buffer, 0, n)
                if (!p.hasRemaining()) {
                    pending = null
                    requeue(p)
                }
                return@withContext n
            }
            // A short wait keeps the caller cancellable; 0 bytes just means "nothing yet".
            val done = try {
                connection.requestWait(50)
            } catch (_: TimeoutException) {
                return@withContext 0
            } catch (e: Exception) {
                if (closed) return@withContext -1
                throw IOException("USB read failed: ${e.message}")
            } ?: run {
                if (closed) return@withContext -1
                throw IOException("USB read failed: the meter left the USB bus (did it restart?)")
            }
            val b = done.clientData as? ByteBuffer ?: return@withContext 0
            b.flip()
            val n = minOf(buffer.size, b.remaining())
            b.get(buffer, 0, n)
            if (b.hasRemaining()) pending = b else requeue(b)
            n
        }
    }

    private fun requeue(b: ByteBuffer) {
        if (closed) return
        b.clear()
        val r = inRequests.firstOrNull { it.clientData === b } ?: return
        if (!r.queue(b)) throw IOException("Cannot queue a USB read")
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            inRequests.forEach {
                it.cancel()
                it.close()
            }
        } catch (_: Exception) {
        }
        try {
            setControlLines(false)
            control?.let { connection.releaseInterface(it) }
            connection.releaseInterface(data)
        } catch (_: Exception) {
        }
        connection.close()
    }

    private fun setControlLines(dtr: Boolean) {
        val iface = control ?: data
        // SET_CONTROL_LINE_STATE: DTR and RTS.
        connection.controlTransfer(0x21, 0x22, if (dtr) 0x03 else 0x00, iface.id, null, 0, 500)
    }

    private fun configure() {
        val iface = control ?: data
        // SET_LINE_CODING: 115200 baud, 1 stop bit, no parity, 8 data bits (ignored by a USB
        // CDC device, but some stacks only start sending after it).
        val coding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0, 0, 8)
        connection.controlTransfer(0x21, 0x20, 0, iface.id, coding, coding.size, 500)
        setControlLines(true)
        // As the desktop app: let the device settle after DTR before the first command.
        Thread.sleep(200)
        // Drop stale bytes left from an earlier session.
        val junk = ByteArray(4096)
        var tries = 0
        while (tries++ < 20 && connection.bulkTransfer(inEp, junk, junk.size, 20) > 0) Unit
        startReads()
    }

    companion object {
        /** Reads kept queued on the IN endpoint, and the size of each. */
        private const val IN_REQUESTS = 4
        private const val IN_REQUEST_BYTES = 16 * 1024

        const val VENDOR_ID = 0x0483
        const val PRODUCT_ID = 0x572A

        fun isOpenOsc(d: UsbDevice) = d.vendorId == VENDOR_ID && d.productId == PRODUCT_ID

        fun findDevice(manager: UsbManager): UsbDevice? = manager.deviceList.values.firstOrNull { isOpenOsc(it) }

        /** Opens the CDC data interface. The caller must already hold USB permission. */
        fun open(manager: UsbManager, device: UsbDevice): UsbCdcTransport {
            var control: UsbInterface? = null
            var data: UsbInterface? = null
            for (i in 0 until device.interfaceCount) {
                val itf = device.getInterface(i)
                when (itf.interfaceClass) {
                    UsbConstants.USB_CLASS_COMM -> if (control == null) control = itf
                    UsbConstants.USB_CLASS_CDC_DATA -> if (data == null) data = itf
                }
            }
            val dataItf = data ?: throw IOException("No serial (CDC) interface on this device")
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (e in 0 until dataItf.endpointCount) {
                val ep = dataItf.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
            }
            if (inEp == null || outEp == null) throw IOException("Serial interface has no bulk endpoints")
            val conn = manager.openDevice(device) ?: throw IOException("Cannot open the USB device (permission?)")
            control?.let { conn.claimInterface(it, true) }
            if (!conn.claimInterface(dataItf, true)) {
                conn.close()
                throw IOException("Cannot claim the USB serial interface")
            }
            val t = UsbCdcTransport(conn, control, dataItf, inEp, outEp, device)
            t.configure()
            return t
        }
    }
}
