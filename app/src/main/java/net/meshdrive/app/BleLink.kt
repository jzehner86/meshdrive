package net.meshdrive.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * BLE link to a MeshCore companion radio. The firmware exposes the Nordic UART Service:
 * the app writes command frames to RX and receives response/push frames as TX notifications,
 * one frame per write/notification.
 */
@SuppressLint("MissingPermission")
class BleLink(private val context: Context) {

    enum class State { DISCONNECTED, CONNECTING, READY }

    companion object {
        private const val TAG = "BleLink"
        val NUS_SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e") // app -> radio
        val NUS_TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e") // radio -> app
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        // Largest MeshCore frame is 172 bytes; ATT overhead is 3.
        private const val WANT_MTU = 185
    }

    private val _state = MutableStateFlow(State.DISCONNECTED)
    val state: StateFlow<State> = _state

    private val _frames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 512)
    /** Every frame the radio sends. */
    val frames: SharedFlow<ByteArray> = _frames

    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private val writeLock = Mutex()
    @Volatile private var pendingWrite: CompletableDeferred<Boolean>? = null
    @Volatile private var ready: CompletableDeferred<Boolean>? = null

    /** Connects and waits until notifications are on. Returns false on failure or timeout. */
    suspend fun connect(device: BluetoothDevice, timeoutMs: Long = 20_000): Boolean {
        close()
        val r = CompletableDeferred<Boolean>()
        ready = r
        _state.value = State.CONNECTING
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        val ok = withTimeoutOrNull(timeoutMs) { r.await() } ?: false
        if (!ok) close()
        return ok
    }

    fun close() {
        val g = gatt
        gatt = null
        rx = null
        if (g != null) {
            try { g.disconnect() } catch (_: Exception) {}
            try { g.close() } catch (_: Exception) {}
        }
        pendingWrite?.complete(false)
        ready?.complete(false)
        _state.value = State.DISCONNECTED
    }

    /** Writes one command frame, waiting for the write to be acknowledged. */
    suspend fun send(frame: ByteArray): Boolean = writeLock.withLock {
        val g = gatt ?: return false
        val c = rx ?: return false
        val done = CompletableDeferred<Boolean>()
        pendingWrite = done
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = frame
                g.writeCharacteristic(c)
            }
        }
        if (!started) {
            pendingWrite = null
            return false
        }
        val ok = withTimeoutOrNull(5_000) { done.await() } ?: false
        pendingWrite = null
        ok
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.i(TAG, "connection state $newState status $status")
            if (g != gatt) {
                // Late callback from a connection we already closed.
                try { g.close() } catch (_: Exception) {}
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!g.requestMtu(WANT_MTU)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                gatt = null
                rx = null
                try { g.close() } catch (_: Exception) {}
                pendingWrite?.complete(false)
                ready?.complete(false)
                _state.value = State.DISCONNECTED
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "mtu $mtu status $status")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(NUS_SERVICE)
            val rxChar = svc?.getCharacteristic(NUS_RX)
            val txChar = svc?.getCharacteristic(NUS_TX)
            if (status != BluetoothGatt.GATT_SUCCESS || rxChar == null || txChar == null) {
                Log.w(TAG, "MeshCore UART service not found (status $status)")
                ready?.complete(false)
                return
            }
            rx = rxChar
            g.setCharacteristicNotification(txChar, true)
            val cccd = txChar.getDescriptor(CCCD)
            if (cccd == null) {
                ready?.complete(false)
                return
            }
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                run {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(cccd)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            // The radio requires an encrypted (bonded) link. If Android had to pair first, this
            // can fail once with an authentication error; the caller simply retries connect().
            val ok = status == BluetoothGatt.GATT_SUCCESS
            if (ok) _state.value = State.READY
            Log.i(TAG, "notifications enabled=$ok status=$status")
            ready?.complete(ok)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pendingWrite?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // Android 13+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == NUS_TX) _frames.tryEmit(value.copyOf())
        }

        // Android 12 and older
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            if (c.uuid == NUS_TX) _frames.tryEmit(v.copyOf())
        }
    }
}
