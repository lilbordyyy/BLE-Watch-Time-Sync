package io.github.lilbordyyy.watchtimesync.ble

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
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.ZonedDateTime
import java.util.UUID

/**
 * Thin Android BluetoothGatt wrapper with CCCD notification setup, FIFO write
 * pacing, and a safety guard blocking PENDING drivers.
 */
@SuppressLint("MissingPermission")
class BleManager(private val context: Context) {
    private val bluetoothAdapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val commandQueue = BleCommandQueue(pacingDelayMs = 60L, commandTimeoutMs = 5_000L)

    fun isBluetoothReady(): Boolean = bluetoothAdapter?.isEnabled == true

    suspend fun scanDevices(
        durationMs: Long = 6_000L,
        onResult: (List<ScanResultItem>) -> Unit,
    ): List<ScanResultItem> = withContext(Dispatchers.Main) {
        val scanner = bluetoothAdapter?.bluetoothLeScanner
            ?: throw IllegalStateException("Bluetooth LE scanner unavailable")

        val found = linkedMapOf<String, ScanResultItem>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val address = device.address ?: return
                val name = result.scanRecord?.deviceName ?: device.name ?: "(unnamed)"
                val uuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
                val match = DriverRegistry.bestMatch(name, uuids)
                found[address] = ScanResultItem(
                    address = address,
                    name = name,
                    rssi = result.rssi,
                    advertisedUuids = uuids,
                    matchedDriverId = match?.id,
                    matchedDriverName = match?.displayName,
                    matchedConfidence = match?.confidence,
                )
                onResult(found.values.sortedByDescending { it.rssi })
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, callback)
        try {
            delay(durationMs)
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
        found.values.sortedByDescending { it.rssi }
    }

    suspend fun inspectDevice(address: String, fallbackName: String): GattInspectionReport =
        withContext(Dispatchers.IO) {
            withConnectedGatt(address) { session ->
                val services = session.discoverServices()
                val serviceInfos = services.map { service ->
                    GattServiceInfo(
                        uuid = service.uuid,
                        characteristics = service.characteristics.map { char ->
                            GattCharacteristicInfo(
                                uuid = char.uuid,
                                properties = decodeProperties(char.properties),
                                descriptors = char.descriptors.map { it.uuid },
                            )
                        },
                    )
                }
                val batteryChar = services
                    .firstOrNull { it.uuid == BATTERY_SERVICE_UUID }
                    ?.characteristics
                    ?.firstOrNull { it.uuid == BATTERY_LEVEL_CHAR_UUID }
                val batteryPercent = if (batteryChar != null) {
                    runCatching { session.readCharacteristic(batteryChar)?.firstOrNull()?.toInt()?.and(0xFF) }
                        .getOrNull()
                } else {
                    null
                }
                GattInspectionReport(
                    deviceName = session.gatt.device.name ?: fallbackName,
                    deviceAddress = address,
                    batteryPercent = batteryPercent,
                    services = serviceInfos,
                )
            }
        }

    suspend fun syncTime(
        address: String,
        driver: WatchDriver,
        now: ZonedDateTime = ZonedDateTime.now(),
    ): Unit = withContext(Dispatchers.IO) {
        if (!driver.canWriteSafely()) {
            throw IllegalStateException(
                "Refusing live write: ${driver.displayName} is '${driver.confidence.label}'",
            )
        }
        val commands = driver.buildSyncCommands(now)
        withConnectedGatt(address) { session ->
            val services = session.discoverServices()
            for (target in driver.notifyTargets) {
                val notifyChar = services
                    .firstOrNull { it.uuid == target.serviceUuid }
                    ?.getCharacteristic(target.characteristicUuid)
                    ?: continue
                session.enableNotifications(notifyChar)
            }
            commandQueue.runAll(commands) { cmd ->
                val char = findCharacteristic(services, cmd)
                    ?: throw IllegalStateException(
                        "Characteristic ${cmd.characteristicUuid} not found in ${cmd.serviceUuid}",
                    )
                session.writeCharacteristic(char, cmd.payload, cmd.withResponse)
            }
        }
    }

    private suspend fun <T> withConnectedGatt(
        address: String,
        block: suspend (GattSession) -> T,
    ): T {
        val adapter = bluetoothAdapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
        val device = adapter.getRemoteDevice(address)
        val session = GattSession()
        val gatt = device.connectGatt(context, false, session.callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IllegalStateException("Failed to open GATT connection")
        session.attach(gatt)

        return try {
            withTimeout(12_000L) { session.connected.await() }
            // Best-effort MTU bump; ignore failures on watches that prefer default MTU.
            runCatching { gatt.requestMtu(247) }
            delay(150L)
            block(session)
        } finally {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    private fun findCharacteristic(
        services: List<android.bluetooth.BluetoothGattService>,
        cmd: GattWriteCommand,
    ): BluetoothGattCharacteristic? {
        return services
            .firstOrNull { it.uuid == cmd.serviceUuid }
            ?.getCharacteristic(cmd.characteristicUuid)
    }

    private fun decodeProperties(props: Int): List<String> {
        val out = mutableListOf<String>()
        if (props and BluetoothGattCharacteristic.PROPERTY_READ != 0) out += "read"
        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) out += "write"
        if (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) out += "write-no-resp"
        if (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) out += "notify"
        if (props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) out += "indicate"
        return out
    }

    private class GattSession {
        lateinit var gatt: BluetoothGatt
        val connected = CompletableDeferred<Unit>()
        private var servicesDeferred: CompletableDeferred<List<android.bluetooth.BluetoothGattService>>? = null
        private var readDeferred: CompletableDeferred<ByteArray?>? = null
        private var writeDeferred: CompletableDeferred<Int>? = null
        private var descriptorWriteDeferred: CompletableDeferred<Int>? = null

        fun attach(bluetoothGatt: BluetoothGatt) {
            gatt = bluetoothGatt
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    connected.complete(Unit)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val err = IllegalStateException("Disconnected (status=$status)")
                    if (!connected.isCompleted) connected.completeExceptionally(err)
                    servicesDeferred?.completeExceptionally(err)
                    readDeferred?.completeExceptionally(err)
                    writeDeferred?.completeExceptionally(err)
                    descriptorWriteDeferred?.completeExceptionally(err)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    servicesDeferred?.complete(gatt.services)
                } else {
                    servicesDeferred?.completeExceptionally(
                        IllegalStateException("Service discovery failed (status=$status)"),
                    )
                }
            }

            @Deprecated("Used on API < 33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    readDeferred?.complete(characteristic.value)
                } else {
                    readDeferred?.complete(null)
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    readDeferred?.complete(value)
                } else {
                    readDeferred?.complete(null)
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                writeDeferred?.complete(status)
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                descriptorWriteDeferred?.complete(status)
            }
        }

        suspend fun discoverServices(): List<android.bluetooth.BluetoothGattService> {
            val deferred = CompletableDeferred<List<android.bluetooth.BluetoothGattService>>()
            servicesDeferred = deferred
            if (!gatt.discoverServices()) {
                throw IllegalStateException("discoverServices() returned false")
            }
            return withTimeout(10_000L) { deferred.await() }
        }

        suspend fun enableNotifications(char: BluetoothGattCharacteristic) {
            gatt.setCharacteristicNotification(char, true)
            val cccd = char.getDescriptor(CCCD_UUID) ?: return
            val deferred = CompletableDeferred<Int>()
            descriptorWriteDeferred = deferred
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, value) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            if (!started) {
                throw IllegalStateException("writeDescriptor() failed to start for ${char.uuid}")
            }
            val status = withTimeout(5_000L) { deferred.await() }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                throw IllegalStateException("CCCD write failed (status=$status) for ${char.uuid}")
            }
        }

        suspend fun readCharacteristic(char: BluetoothGattCharacteristic): ByteArray? {
            val deferred = CompletableDeferred<ByteArray?>()
            readDeferred = deferred
            if (!gatt.readCharacteristic(char)) return null
            return withTimeout(5_000L) { deferred.await() }
        }

        suspend fun writeCharacteristic(
            char: BluetoothGattCharacteristic,
            payload: ByteArray,
            withResponse: Boolean,
        ) {
            val writeType = if (withResponse) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            val deferred = CompletableDeferred<Int>()
            writeDeferred = deferred

            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(char, payload, writeType) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                char.writeType = writeType
                @Suppress("DEPRECATION")
                char.value = payload
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
            if (!started) {
                throw IllegalStateException("writeCharacteristic() failed to start for ${char.uuid}")
            }
            val status = withTimeout(5_000L) { deferred.await() }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                throw IllegalStateException("GATT write failed (status=$status) for ${char.uuid}")
            }
        }
    }

    companion object {
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
