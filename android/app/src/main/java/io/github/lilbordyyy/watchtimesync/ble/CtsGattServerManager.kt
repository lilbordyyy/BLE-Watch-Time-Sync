package io.github.lilbordyyy.watchtimesync.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver

@SuppressLint("MissingPermission")
internal class CtsGattServerManager(private val context: Context) : CtsServerController {
    private val profile = CtsGattServerProfile()
    override val status = profile.status

    @Volatile
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    @Volatile
    private var currentTimeCharacteristic: BluetoothGattCharacteristic? = null
    private val lifecycleLock = Any()

    private val transport = object : CtsGattServerTransport {
        override fun notify(peer: Any, value: ByteArray): Boolean {
            val device = peer as? BluetoothDevice ?: return false
            val server = gattServer ?: return false
            val characteristic = currentTimeCharacteristic ?: return false
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, characteristic, false, value) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = value
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, characteristic, false)
                }
            } catch (_: SecurityException) {
                profile.updateServerState(
                    running = profile.status.value.isRunning,
                    advertising = profile.status.value.isAdvertising,
                    message = "Bluetooth Connect permission required",
                )
                false
            }
        }

        override fun clear() {
            val server = gattServer
            gattServer = null
            currentTimeCharacteristic = null
            try {
                server?.clearServices()
            } catch (_: SecurityException) {
                // Always close the server even if permission was revoked during shutdown.
            } finally {
                try {
                    server?.close()
                } catch (_: SecurityException) {
                    // The profile is reset by the coordinator even if the platform rejects close.
                }
            }
        }
    }

    private val coordinator = CtsGattServerCoordinator(profile, transport)

    private fun createGattCallback(serverProvider: () -> BluetoothGattServer?): BluetoothGattServerCallback =
        object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (!isServerCallbackActive(serverProvider() === gattServer, profile.status.value.isRunning)) return
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> coordinator.onConnected(device)
                    BluetoothProfile.STATE_DISCONNECTED -> coordinator.onDisconnected(device)
                }
            }

            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                synchronized(lifecycleLock) {
                    val callbackServer = serverProvider()
                    if (handleServiceAddedFailure(
                            isActiveServer = callbackServer != null && gattServer === callbackServer,
                            status = status,
                            serviceUuid = service.uuid,
                            stopServer = { stop() },
                            profile = profile,
                        )
                    ) {
                        return
                    }
                }
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (!isServerCallbackActive(serverProvider() === gattServer, profile.status.value.isRunning)) return
                val knownCharacteristic = characteristic.uuid == StandardCtsDriver.CHAR_UUID ||
                    characteristic.uuid == StandardCtsDriver.LOCAL_TIME_INFO_CHAR_UUID ||
                    (
                        characteristic.uuid == StandardCtsDriver.REFERENCE_TIME_INFO_CHAR_UUID &&
                            profile.status.value.referenceTimeInfoEnabled
                        )
                val value = if (knownCharacteristic) coordinator.read(characteristic.uuid, offset) else null
                val responseStatus = when {
                    !knownCharacteristic -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    value == null -> BluetoothGatt.GATT_INVALID_OFFSET
                    else -> BluetoothGatt.GATT_SUCCESS
                }
                sendResponse(device, requestId, responseStatus, offset, value)
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                descriptor: BluetoothGattDescriptor,
            ) {
                if (!isServerCallbackActive(serverProvider() === gattServer, profile.status.value.isRunning)) return
                val knownDescriptor = descriptor.uuid == CtsGattServerProfile.CCCD_UUID &&
                    descriptor.characteristic?.uuid == StandardCtsDriver.CHAR_UUID
                val value = if (knownDescriptor) coordinator.readCccd(device, offset) else null
                val responseStatus = when {
                    !knownDescriptor -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    value == null -> BluetoothGatt.GATT_INVALID_OFFSET
                    else -> BluetoothGatt.GATT_SUCCESS
                }
                sendResponse(device, requestId, responseStatus, offset, value)
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (!isServerCallbackActive(serverProvider() === gattServer, profile.status.value.isRunning)) return
                val knownDescriptor = descriptor.uuid == CtsGattServerProfile.CCCD_UUID &&
                    descriptor.characteristic?.uuid == StandardCtsDriver.CHAR_UUID
                val valid = knownDescriptor && !preparedWrite && value != null &&
                    coordinator.writeCccd(device, offset, value)
                if (responseNeeded) {
                    sendResponse(
                        device,
                        requestId,
                        if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                        offset,
                        null,
                    )
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (!isServerCallbackActive(serverProvider() === gattServer, profile.status.value.isRunning)) return
                if (responseNeeded) {
                    sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
                }
            }
        }

    override fun start(advertise: Boolean) {
        synchronized(lifecycleLock) {
            if (profile.status.value.isRunning) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                profile.updateServerState(false, message = "Bluetooth Connect permission required")
                return
            }
            val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bluetoothManager?.adapter
            if (adapter == null) {
                profile.updateServerState(false, message = "Bluetooth adapter unavailable")
                return
            }
            if (!adapter.isEnabled) {
                profile.updateServerState(false, message = "Enable Bluetooth first")
                return
            }
            var openedServer: BluetoothGattServer? = null
            val callback = createGattCallback { openedServer }
            val server = try {
                bluetoothManager.openGattServer(context, callback)
            } catch (_: SecurityException) {
                profile.updateServerState(false, message = "Bluetooth permission required")
                return
            }
            if (server == null) {
                profile.updateServerState(false, message = "GATT server unavailable")
                return
            }
            openedServer = server
            gattServer = server
            val service = createService()
            if (!server.addService(service)) {
                coordinator.shutdown()
                profile.updateServerState(false, message = "Could not add CTS service")
                return
            }
            profile.updateServerState(true, message = "Running")
            if (advertise) {
                startAdvertising(adapter)
            } else {
                profile.setAdvertising(false, "Running without advertising (bonded watches only)")
            }
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            val currentAdvertiser = advertiser
            val currentCallback = advertiseCallback
            advertiser = null
            advertiseCallback = null
            if (currentAdvertiser != null && currentCallback != null) {
                try {
                    currentAdvertiser.stopAdvertising(currentCallback)
                } catch (_: SecurityException) {
                    // Closing the server still clears its resources if advertising permission was revoked.
                }
            }
            coordinator.shutdown()
        }
    }

    override fun pushTimeNotification() {
        coordinator.pushTimeNotification()
    }

    override fun onPermissionDenied() {
        profile.updateServerState(false, message = "Bluetooth Connect permission denied")
    }

    override fun setReferenceTimeInfoEnabled(enabled: Boolean) {
        synchronized(lifecycleLock) {
            if (profile.status.value.referenceTimeInfoEnabled == enabled) return
            profile.setReferenceTimeInfoEnabled(enabled)
            val server = gattServer ?: return
            try {
                server.clearServices()
                profile.clearSubscriptions()
                if (!server.addService(createService())) {
                    handleToggleAddServiceFailure(stopServer = { stop() }, profile = profile)
                }
            } catch (_: SecurityException) {
                profile.updateServerState(
                    running = profile.status.value.isRunning,
                    advertising = profile.status.value.isAdvertising,
                    message = "Bluetooth Connect permission required",
                )
            }
        }
    }

    private fun createService(): BluetoothGattService {
        val service = BluetoothGattService(
            StandardCtsDriver.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val timeCharacteristic = BluetoothGattCharacteristic(
            StandardCtsDriver.CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        timeCharacteristic.addDescriptor(
            BluetoothGattDescriptor(
                CtsGattServerProfile.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        currentTimeCharacteristic = timeCharacteristic
        service.addCharacteristic(timeCharacteristic)
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                StandardCtsDriver.LOCAL_TIME_INFO_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ),
        )
        if (profile.status.value.referenceTimeInfoEnabled) {
            service.addCharacteristic(
                BluetoothGattCharacteristic(
                    StandardCtsDriver.REFERENCE_TIME_INFO_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ,
                ),
            )
        }
        return service
    }

    private fun startAdvertising(adapter: BluetoothAdapter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
        ) {
            profile.setAdvertising(false, "Running without advertising (permission not granted)")
            return
        }
        if (!adapter.isMultipleAdvertisementSupported) {
            profile.setAdvertising(false, "Running without advertising (advertiser unavailable)")
            return
        }
        val leAdvertiser = try {
            adapter.bluetoothLeAdvertiser
        } catch (_: SecurityException) {
            profile.setAdvertising(false, "Running without advertising (permission denied)")
            return
        }
        if (leAdvertiser == null) {
            profile.setAdvertising(false, "Running without advertising (advertiser unavailable)")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(StandardCtsDriver.SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                synchronized(lifecycleLock) {
                    if (advertiseCallback === this && profile.status.value.isRunning) {
                        profile.setAdvertising(true, "Running and advertising")
                    }
                }
            }

            override fun onStartFailure(errorCode: Int) {
                synchronized(lifecycleLock) {
                    if (advertiseCallback === this) {
                        advertiseCallback = null
                        advertiser = null
                        if (profile.status.value.isRunning) {
                            profile.setAdvertising(false, "Running without advertising (error $errorCode)")
                        }
                    }
                }
            }
        }
        advertiser = leAdvertiser
        advertiseCallback = callback
        try {
            leAdvertiser.startAdvertising(settings, data, callback)
        } catch (_: SecurityException) {
            advertiser = null
            advertiseCallback = null
            profile.setAdvertising(false, "Running without advertising (permission denied)")
        } catch (_: IllegalStateException) {
            advertiser = null
            advertiseCallback = null
            profile.setAdvertising(false, "Running without advertising (advertiser unavailable)")
        }
    }

    private fun sendResponse(
        device: BluetoothDevice,
        requestId: Int,
        status: Int,
        offset: Int,
        value: ByteArray?,
    ) {
        try {
            gattServer?.sendResponse(device, requestId, status, offset, value)
        } catch (_: SecurityException) {
            profile.updateServerState(
                running = profile.status.value.isRunning,
                advertising = profile.status.value.isAdvertising,
                message = "Bluetooth Connect permission required",
            )
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        internal fun isServerCallbackActive(isActiveServer: Boolean, isRunning: Boolean): Boolean =
            isActiveServer && isRunning

        internal fun handleToggleAddServiceFailure(
            stopServer: () -> Unit,
            profile: CtsGattServerProfile,
        ) {
            stopServer()
            profile.updateServerState(running = false, advertising = false, message = "Could not update CTS service")
        }

        internal fun handleServiceAddedFailure(
            isActiveServer: Boolean,
            status: Int,
            serviceUuid: java.util.UUID,
            stopServer: () -> Unit,
            profile: CtsGattServerProfile,
        ): Boolean {
            if (!isActiveServer) return false
            if (status != BluetoothGatt.GATT_SUCCESS && serviceUuid == StandardCtsDriver.SERVICE_UUID) {
                stopServer()
                profile.updateServerState(running = false, advertising = false, message = "Could not add CTS service")
                return true
            }
            return false
        }
    }
}
