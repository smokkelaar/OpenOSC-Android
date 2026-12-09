package org.openosc.android.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.openosc.core.scpi.LinkClosedException
import org.openosc.core.scpi.Transport
import java.io.IOException
import java.util.UUID

data class BleDevice(val name: String, val address: String, val rssi: Int)

/**
 * SCPI over Bluetooth LE through the OpenOSC Wireless Module (ESP32-C3): the Nordic UART
 * Service, commands written to RX, replies notified on TX. Pairing uses the BLE PIN shown
 * on the instrument (Android asks for it in its own dialog).
 */
@SuppressLint("MissingPermission") // The UI asks for the Bluetooth permissions before any call here.
class BleTransport private constructor(
    private val gatt: BluetoothGatt,
    private val rx: BluetoothGattCharacteristic,
    private val callback: Callback,
    name: String,
) : Transport {
    override val description: String = "Bluetooth $name"

    private var pending: ByteArray? = null
    private var pendingAt = 0
    private val writeLock = Mutex()

    override suspend fun write(data: ByteArray) {
        if (callback.closed) throw LinkClosedException("Bluetooth link closed")
        writeLock.withLock {
            val chunk = (callback.mtu - 3).coerceIn(20, 512)
            var at = 0
            while (at < data.size) {
                val end = minOf(data.size, at + chunk)
                val part = data.copyOfRange(at, end)
                val done = CompletableDeferred<Int>()
                callback.writeDone = done
                if (!startWrite(part)) {
                    // The stack is busy with the previous operation: retry shortly.
                    delay(10)
                    if (!startWrite(part)) throw IOException("Bluetooth write refused")
                }
                val status = withTimeoutOrNull(5000) { done.await() } ?: throw IOException("Bluetooth write timed out")
                if (status != BluetoothGatt.GATT_SUCCESS) throw IOException("Bluetooth write failed ($status)")
                at = end
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun startWrite(part: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(rx, part, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            rx.value = part
            gatt.writeCharacteristic(rx)
        }

    override suspend fun read(buffer: ByteArray): Int {
        var chunk = pending
        if (chunk == null) {
            if (callback.closed && callback.inbox.isEmpty) return -1
            chunk = withTimeoutOrNull(50) { callback.inbox.receiveCatching().getOrNull() } ?: return if (callback.closed) -1 else 0
            pending = chunk
            pendingAt = 0
        }
        val n = minOf(buffer.size, chunk.size - pendingAt)
        System.arraycopy(chunk, pendingAt, buffer, 0, n)
        pendingAt += n
        if (pendingAt >= chunk.size) pending = null
        return n
    }

    override fun close() {
        callback.closed = true
        try {
            gatt.disconnect()
            gatt.close()
        } catch (_: Exception) {
        }
    }

    private class Callback : BluetoothGattCallback() {
        val inbox = Channel<ByteArray>(Channel.UNLIMITED)
        @Volatile var closed = false
        @Volatile var mtu = 23
        val connected = CompletableDeferred<Boolean>()
        val mtuDone = CompletableDeferred<Int>()
        val services = CompletableDeferred<Boolean>()
        @Volatile var descriptorDone = CompletableDeferred<Int>()
        @Volatile var writeDone: CompletableDeferred<Int>? = null

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.complete(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                closed = true
                connected.complete(false)
                services.complete(false)
                writeDone?.complete(-1)
                descriptorDone.complete(-1)
                inbox.close()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
            mtuDone.complete(mtu)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            services.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorDone.complete(status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeDone?.complete(status)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == TX) inbox.trySend(value.copyOf())
        }

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == TX) characteristic.value?.let { inbox.trySend(it.copyOf()) }
        }
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** The permissions to ask for before scanning and connecting. */
        fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }

        fun adapter(context: Context): BluetoothAdapter? =
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

        /** Looks for Wireless Modules advertising the UART service, updating [found] as they appear. */
        suspend fun scan(context: Context, found: MutableStateFlow<List<BleDevice>>, timeoutMs: Long = 6000) {
            val adapter = adapter(context) ?: throw IOException("This phone has no Bluetooth")
            if (!adapter.isEnabled) throw IOException("Bluetooth is off")
            val scanner = adapter.bluetoothLeScanner ?: throw IOException("Bluetooth LE scanning is not available")
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val d = result.device
                    val name = result.scanRecord?.deviceName ?: d.name ?: d.address
                    val entry = BleDevice(name, d.address, result.rssi)
                    found.value = (found.value.filter { it.address != d.address } + entry).sortedByDescending { it.rssi }
                }
            }
            val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(filters, settings, cb)
            try {
                delay(timeoutMs)
            } finally {
                try {
                    scanner.stopScan(cb)
                } catch (_: Exception) {
                }
            }
        }

        suspend fun connect(context: Context, address: String, name: String): BleTransport {
            val adapter = adapter(context) ?: throw IOException("This phone has no Bluetooth")
            val device = adapter.getRemoteDevice(address)
            if (device.bondState != BluetoothDevice.BOND_BONDED) bond(context, device)
            val cb = Callback()
            val gatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
                ?: throw IOException("Could not start a Bluetooth connection")
            try {
                if (!withTimeout(20_000) { cb.connected.await() }) throw IOException("$name did not accept the connection")
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (gatt.requestMtu(247)) withTimeoutOrNull(5000) { cb.mtuDone.await() }
                if (!gatt.discoverServices()) throw IOException("Service discovery did not start")
                if (!withTimeout(15_000) { cb.services.await() }) throw IOException("Service discovery failed")
                val service = gatt.getService(SERVICE) ?: throw IOException("$name has no SCPI UART service")
                val rx = service.getCharacteristic(RX) ?: throw IOException("UART RX characteristic missing")
                val tx = service.getCharacteristic(TX) ?: throw IOException("UART TX characteristic missing")
                gatt.setCharacteristicNotification(tx, true)
                val cccd = tx.getDescriptor(CCCD) ?: throw IOException("UART TX cannot notify")
                cb.descriptorDone = CompletableDeferred()
                if (!enableNotifications(gatt, cccd)) throw IOException("Could not enable notifications")
                val status = withTimeout(30_000) { cb.descriptorDone.await() }
                if (status != BluetoothGatt.GATT_SUCCESS) throw IOException("Notifications refused ($status); pair with the PIN shown on the meter")
                return BleTransport(gatt, rx, cb, name)
            } catch (e: Exception) {
                cb.closed = true
                gatt.disconnect()
                gatt.close()
                throw e
            }
        }

        @Suppress("DEPRECATION")
        private fun enableNotifications(gatt: BluetoothGatt, cccd: BluetoothGattDescriptor): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS
            } else {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt.writeDescriptor(cccd)
            }

        /** Pairs with the module; Android shows its PIN dialog. */
        private suspend fun bond(context: Context, device: BluetoothDevice) {
            val result = CompletableDeferred<Boolean>()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    @Suppress("DEPRECATION")
                    val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (d?.address != device.address) return
                    when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                        BluetoothDevice.BOND_BONDED -> result.complete(true)
                        BluetoothDevice.BOND_NONE -> result.complete(false)
                    }
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
            try {
                if (!device.createBond()) {
                    // Already bonding, or the module needs no bond: carry on and let GATT decide.
                    if (device.bondState != BluetoothDevice.BOND_BONDING) return
                }
                val ok = withTimeoutOrNull(90_000) { result.await() }
                if (ok == false) throw IOException("Pairing failed or was cancelled. Use the BLE PIN shown on the meter.")
            } finally {
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: Exception) {
                }
            }
        }
    }
}
