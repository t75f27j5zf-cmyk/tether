package app.tether.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import app.tether.simplus.SimplusWire
import java.util.UUID

/**
 * Test build only: poses as a SIMPlus adapter to learn whether the SIMPlus app finds it, connects and what it asks.
 * Answers the device check and nothing else; places no call and sends no text. No pairing or encryption: any SIMPlus
 * app nearby can connect, which is why this must not gain access to calls or texts without an owner check.
 */
@SuppressLint("MissingPermission")
class SimplusProbe(private val ctx: Context) {
    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var dataOut: BluetoothGattCharacteristic? = null
    private val deframer = SimplusWire.Deframer()
    private val pending = ArrayDeque<ByteArray>()
    private var sending = false
    private var mtu = 23

    fun start() {
        if (server != null) return
        val advertiser = manager.adapter?.takeIf { it.isEnabled }?.bluetoothLeAdvertiser ?: return
        val s = manager.openGattServer(ctx, callback) ?: return log("no GATT server")
        server = s
        val service = BluetoothGattService(uuid(SimplusWire.SERVICE), BluetoothGattService.SERVICE_TYPE_PRIMARY)
        dataOut = notifying(SimplusWire.DATA_OUT).also { service.addCharacteristic(it) }
        service.addCharacteristic(notifying(SimplusWire.FLOW))
        service.addCharacteristic(BluetoothGattCharacteristic(uuid(SimplusWire.DATA_IN),
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE))
        s.addService(service)
        val settings = AdvertiseSettings.Builder().setConnectable(true).setTimeout(0)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build()
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(uuid(SimplusWire.SERVICE))).build()
        // Made-up identity. The company id 0xFFFF is the one reserved for testing; the Android app ignores it.
        val identity = SimplusWire.identity(byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x12, 0x34, 0x56), byteArrayOf(1, 2, 3, 4), 0x5A)
        val response = AdvertiseData.Builder().addManufacturerData(0xFFFF, identity).setIncludeDeviceName(true).build()
        advertiser.startAdvertising(settings, data, response, advertising)
    }

    fun stop() {
        runCatching { manager.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertising) }
        runCatching { server?.close() }
        server = null
    }

    private val advertising = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = log("advertising")
        override fun onStartFailure(errorCode: Int) =
            log("advertising failed ($errorCode); 1 means the phone's Bluetooth name is too long (11 characters at most)")
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            log("link state $newState (status $status)")
        }

        override fun onMtuChanged(device: BluetoothDevice, value: Int) { mtu = value; log("MTU $value") }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            log("subscribed to ..${descriptor.characteristic.uuid.toString().takeLast(2)}")
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (characteristic.uuid != uuid(SimplusWire.DATA_IN)) return
            if (preparedWrite) return log("long write: not handled")
            synchronized(this@SimplusProbe) {
                for (p in deframer.feed(value)) {
                    if (p.channel != SimplusWire.CH_CONTROL) { log("channel ${p.channel}, ${p.payload.size} bytes"); continue }
                    val id = p.payload[0].toInt() and 0xFF
                    log("command: ${SimplusWire.commandName(id)}, ${p.payload.size} bytes")
                    if (id == SimplusWire.CMD_DEV_CHECK) send(device, SimplusWire.frame(SimplusWire.CH_CONTROL, SimplusWire.deviceStatus()))
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(this@SimplusProbe) { sending = false; next(device) }
        }
    }

    private fun send(device: BluetoothDevice, bytes: ByteArray) {
        bytes.toList().chunked(mtu - 3).forEach { pending.add(it.toByteArray()) }
        next(device)
    }

    @Suppress("DEPRECATION")
    private fun next(device: BluetoothDevice) {
        val c = dataOut ?: return
        if (sending) return
        c.value = pending.removeFirstOrNull() ?: return
        sending = server?.notifyCharacteristicChanged(device, c, false) == true
    }

    private fun notifying(id: String) = BluetoothGattCharacteristic(uuid(id),
        BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ).apply {
        addDescriptor(BluetoothGattDescriptor(BlePeripheral.CCCD,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
    }

    private fun uuid(s: String) = UUID.fromString(s)

    private fun log(m: String) {
        Log.i(BlePeripheral.TAG, "simplus: $m")
        LinkLog.add("simplus: $m")
    }
}
