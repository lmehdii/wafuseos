package com.fuseos.app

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
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

@SuppressLint("MissingPermission")
class FuseBleServer(
    private val context: Context,
    private val onMessage: (kind: Byte, body: ByteArray) -> Unit,
    private val onConnectionState: (connected: Boolean) -> Unit,
    private val onError: (String) -> Unit
) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var subscribedDevice: BluetoothDevice? = null
    private var negotiatedMtu = 23
    private val reassembler = BleReassembler()
    private val notifyMutex = Mutex()
    @Volatile private var notifyAck: CompletableDeferred<Boolean>? = null
    @Volatile private var pendingAdvTag: ByteArray? = null
    @Volatile private var ptaPaused = false
    private var currentAdvCallback: AdvertiseCallback? = null

    fun start(tagBytes: ByteArray) {
        stop()
        val adapter = btManager?.adapter ?: run { onError("Bluetooth adapter unavailable."); return }
        if (!adapter.isEnabled) { onError("Enable Bluetooth for invisible discovery."); return }
        pendingAdvTag = tagBytes.copyOf(8)
        ptaPaused = false
        setupGattServer()
    }

    /** Stops BLE advertising when 5 GHz Wi-Fi Direct is active to eliminate RTL8821CE antenna contention. */
    fun pauseAdvertisingForPta() {
        ptaPaused = true
        stopAdvertisingOnly()
    }

    fun resumeAdvertising(tagBytes: ByteArray) {
        ptaPaused = false
        pendingAdvTag = tagBytes.copyOf(8)
        if (gattServer != null && subscribedDevice == null) {
            stopAdvertisingOnly()
            startAdvertising(pendingAdvTag!!)
        }
    }

    fun updateBeaconTag(tagBytes: ByteArray) {
        pendingAdvTag = tagBytes.copyOf(8)
        if (!ptaPaused && gattServer != null) {
            stopAdvertisingOnly()
            startAdvertising(pendingAdvTag!!)
        }
    }

    private fun setupGattServer() {
        val server = btManager?.openGattServer(context, object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                if (status == BluetoothGatt.GATT_SUCCESS && service.uuid == FuseProtocol.SERVICE_UUID) {
                    if (!ptaPaused) pendingAdvTag?.let { startAdvertising(it) }
                } else {
                    onError("GATT service registration failed ($status).")
                }
            }

            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothGatt.STATE_DISCONNECTED && device == subscribedDevice) {
                    subscribedDevice = null
                    negotiatedMtu = 23
                    notifyAck?.complete(false)
                    onConnectionState(false)
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                negotiatedMtu = mtu.coerceIn(23, 517)
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
            ) {
                if (descriptor.uuid == FuseProtocol.CCCD_UUID) {
                    if (value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                        subscribedDevice = device
                        stopAdvertisingOnly()
                        onConnectionState(true)
                    } else if (device == subscribedDevice) {
                        subscribedDevice = null
                        onConnectionState(false)
                    }
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                }
                if (characteristic.uuid == FuseProtocol.CHAR_RX_UUID) {
                    val full = reassembler.feed(value) ?: return
                    if (full.isNotEmpty()) onMessage(full[0], full.copyOfRange(1, full.size))
                }
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) {
                notifyAck?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }) ?: run { onError("Could not open BLE GATT server."); return }

        val service = BluetoothGattService(FuseProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(
            FuseProtocol.CHAR_RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val tx = BluetoothGattCharacteristic(
            FuseProtocol.CHAR_TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        tx.addDescriptor(
            BluetoothGattDescriptor(
                FuseProtocol.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        gattServer = server
        txChar = tx
        server.addService(service)
    }

    private fun startAdvertising(tagBytes: ByteArray) {
        val adv = btManager?.adapter?.bluetoothLeAdvertiser ?: run {
            onError("BLE advertising unsupported on this device."); return
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val primary = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(FuseProtocol.SERVICE_UUID))
            .build()
        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addManufacturerData(FuseProtocol.MANUF_ID, tagBytes.copyOf(8))
            .build()
        val cb = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) = onError("BLE advertise failed ($errorCode).")
        }
        currentAdvCallback = cb
        adv.startAdvertising(settings, primary, scanResp, cb)
    }

    suspend fun sendPayload(kind: Byte, body: ByteArray): Boolean {
        val dev = subscribedDevice ?: return false
        val server = gattServer ?: return false
        val ch = txChar ?: return false
        val chunks = BleChunker.split(byteArrayOf(kind) + body, (negotiatedMtu - 5).coerceIn(18, 240))
        return notifyMutex.withLock {
            for (part in chunks) {
                val ack = CompletableDeferred<Boolean>()
                notifyAck = ack
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(dev, ch, false, part) == 0
                } else {
                    @Suppress("DEPRECATION")
                    ch.value = part
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(dev, ch, false)
                }
                if (!ok) { notifyAck = null; return@withLock false }
                val delivered = withTimeoutOrNull(3000L) { ack.await() } ?: false
                notifyAck = null
                if (!delivered) return@withLock false
            }
            true
        }
    }

    private fun stopAdvertisingOnly() {
        currentAdvCallback?.let { cb -> runCatching { advertiser?.stopAdvertising(cb) } }
        currentAdvCallback = null
    }

    fun stop() {
        stopAdvertisingOnly()
        subscribedDevice = null
        notifyAck?.complete(false)
        runCatching { gattServer?.close() }
        gattServer = null
        txChar = null
    }
}
