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
import android.location.LocationManager
import android.os.Build
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import io.github.lilbordyyy.watchtimesync.driver.SmFitDom3Driver
import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver
import io.github.lilbordyyy.watchtimesync.alignToSecondBoundary
import io.github.lilbordyyy.watchtimesync.applyTimePolicy
import io.github.lilbordyyy.watchtimesync.validateTimeZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Thin Android BluetoothGatt wrapper with serialized BLE operations, CCCD
 * notification setup, FIFO write pacing, DOM 3 (SMA BLE v3) IDENTITY/SESSION
 * handshake + ACK waits, and a safety guard blocking PENDING drivers.
 */
@SuppressLint("MissingPermission")
class BleManager(private val context: Context) {
    private val bluetoothAdapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val sessionPrefs by lazy {
        context.getSharedPreferences(SESSION_PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val commandQueue = BleCommandQueue(pacingDelayMs = 60L, commandTimeoutMs = 5_000L)

    fun isBluetoothReady(): Boolean = bluetoothAdapter?.isEnabled == true

    fun isLocationReadyForScan(): Boolean {
        if (!requiresLocationForScan(Build.VERSION.SDK_INT)) return true
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        return locationManager?.isLocationEnabled == true
    }

    fun clearSession(address: String) {
        sessionPrefs.edit().remove(address.uppercase()).apply()
    }

    private suspend fun <T> withExclusiveBle(
        waitForLock: Boolean = false,
        block: suspend () -> T,
    ): T = runWithExclusiveMutex(processOperationMutex, waitForLock, block)

    suspend fun scanDevices(
        durationMs: Long = 6_000L,
        onResult: (List<ScanResultItem>) -> Unit,
    ): List<ScanResultItem> = withExclusiveBle {
        withContext(Dispatchers.Main) {
            val scanner = bluetoothAdapter?.bluetoothLeScanner
                ?: throw IllegalStateException("Bluetooth LE scanner unavailable")

            val found = ConcurrentHashMap<String, ScanResultItem>()
            val scanError = CompletableDeferred<Int>()
            val lastUiUpdateNs = AtomicLong(0L)
            val uiThrottleNs = 250_000_000L
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val device = result.device ?: return
                    val address = device.address ?: return
                    val name = result.scanRecord?.deviceName ?: device.name ?: "(unnamed)"
                    val uuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
                    found.compute(address) { _, existing ->
                        mergeScanResult(existing, address, name, result.rssi, uuids)
                    }
                    val nowNs = System.nanoTime()
                    val prevNs = lastUiUpdateNs.get()
                    if (prevNs == 0L || nowNs - prevNs >= uiThrottleNs) {
                        if (lastUiUpdateNs.compareAndSet(prevNs, nowNs)) {
                            onResult(found.values.sortedByDescending { it.rssi })
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    scanError.complete(errorCode)
                }
            }

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, callback)
            try {
                val failedCode = withTimeoutOrNull(durationMs) { scanError.await() }
                if (failedCode != null) {
                    throw IllegalStateException("BLE scan failed (code=$failedCode)")
                }
            } finally {
                runCatching { scanner.stopScan(callback) }
            }
            found.values.sortedByDescending { it.rssi }
        }
    }

    suspend fun inspectDevice(address: String, fallbackName: String): GattInspectionReport =
        withExclusiveBle {
            withContext(Dispatchers.IO) {
                withConnectedGatt(address, requestMtu = false) { session ->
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
                        readOptionalBatteryPercent { session.readCharacteristic(batteryChar) }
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
        }

    suspend fun syncTime(
        address: String,
        driver: WatchDriver,
        nowProvider: () -> ZonedDateTime = { ZonedDateTime.now() },
        timeZoneId: String? = null,
        offsetSeconds: Int = 0,
        waitForLock: Boolean = false,
        allowInteractiveBind: Boolean = true,
        onStage: (SyncStage) -> Unit = {},
        onDriftSample: (Double) -> Unit = {},
    ): ZonedDateTime = withExclusiveBle(waitForLock = waitForLock) {
        withContext(Dispatchers.IO) {
            if (!driver.canWriteSafely()) {
                throw IllegalStateException(
                    "Refusing live write: ${driver.displayName} is '${driver.confidence.label}'",
                )
            }
            val watchZone = validateTimeZoneId(timeZoneId)
            onStage(SyncStage.CONNECTING)
            if (driver is SmFitDom3Driver) {
                return@withContext syncSmFitDom3(
                    address = address,
                    driver = driver,
                    nowProvider = nowProvider,
                    timeZoneId = timeZoneId,
                    offsetSeconds = offsetSeconds,
                    allowInteractiveBind = allowInteractiveBind,
                    onStage = onStage,
                )
            }
            withConnectedGatt(address, requestMtu = driver.needsExtendedMtu) { session ->
                val services = session.discoverServices()
                if (driver.notifyTargets.isNotEmpty()) {
                    onStage(SyncStage.ENABLING_NOTIFICATIONS)
                }
                enableDriverNotifications(session, services, driver)
                var actualSyncedAt = nowProvider()
                if (driver.alignToSecondBoundary) {
                    val zone = actualSyncedAt.zone
                    val instant = alignToSecondBoundary(
                        nowProvider = { nowProvider().toInstant() },
                    )
                    actualSyncedAt = ZonedDateTime.ofInstant(instant, zone)
                }
                onStage(SyncStage.WRITING_TIME)
                if (driver is StandardCtsDriver) {
                    val currentTime = services
                        .firstOrNull { it.uuid == StandardCtsDriver.SERVICE_UUID }
                        ?.getCharacteristic(StandardCtsDriver.CHAR_UUID)
                    if (
                        currentTime != null &&
                        (currentTime.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0
                    ) {
                        runOptionalGattStep {
                            val readAtTarget = applyTimePolicy(nowProvider(), timeZoneId, offsetSeconds)
                            val readback = session.readCharacteristic(currentTime)
                            if (readback != null) {
                                onDriftSample(StandardCtsDriver.calculateDriftSeconds(readback, readAtTarget))
                            }
                        }
                    }
                    actualSyncedAt = nowProvider()
                }
                val targetTime = applyTimePolicy(actualSyncedAt, timeZoneId, offsetSeconds)
                val commands = driver.buildSyncCommands(targetTime)
                commandQueue.runAll(commands) { cmd ->
                    val char = findCharacteristic(services, cmd)
                        ?: throw IllegalStateException(
                            "Characteristic ${cmd.characteristicUuid} not found in ${cmd.serviceUuid}",
                        )
                    val withResponse = resolveCommandWriteWithResponse(driver, cmd, char.properties)
                    session.writeCharacteristic(char, cmd.payload, withResponse)
                }
                if (driver is StandardCtsDriver) {
                    val localInfo = services
                        .firstOrNull { it.uuid == StandardCtsDriver.SERVICE_UUID }
                        ?.getCharacteristic(StandardCtsDriver.LOCAL_TIME_INFO_CHAR_UUID)
                    if (localInfo != null) {
                        val withResponse = selectCtsLocalTimeWriteWithResponse(localInfo.properties)
                        if (withResponse != null) {
                            val localInfoInstant = actualSyncedAt.withZoneSameInstant(watchZone)
                            val command = GattWriteCommand(
                                serviceUuid = StandardCtsDriver.SERVICE_UUID,
                                characteristicUuid = StandardCtsDriver.LOCAL_TIME_INFO_CHAR_UUID,
                                payload = StandardCtsDriver.encodeLocalTimeInfo(localInfoInstant),
                                withResponse = withResponse,
                            )
                            runOptionalGattStep {
                                commandQueue.runAll(listOf(command)) { cmd ->
                                    session.writeCharacteristic(localInfo, cmd.payload, cmd.withResponse)
                                }
                            }
                        }
                    }
                }
                actualSyncedAt
            }
        }
    }

    private suspend fun syncSmFitDom3(
        address: String,
        driver: SmFitDom3Driver,
        nowProvider: () -> ZonedDateTime,
        timeZoneId: String?,
        offsetSeconds: Int,
        allowInteractiveBind: Boolean,
        onStage: (SyncStage) -> Unit,
    ): ZonedDateTime {
        return withConnectedGatt(address, requestMtu = driver.needsExtendedMtu) { session ->
            val services = session.discoverServices()
            if (driver.notifyTargets.isNotEmpty()) {
                onStage(SyncStage.ENABLING_NOTIFICATIONS)
            }
            enableDriverNotifications(session, services, driver)

            val sessionKey = address.uppercase()
            val cachedSessionId = if (sessionPrefs.contains(sessionKey)) {
                sessionPrefs.getInt(sessionKey, 0).takeIf { it != 0 }
            } else {
                null
            }

            runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = cachedSessionId,
                nowProvider = nowProvider,
                timeZoneId = timeZoneId,
                offsetSeconds = offsetSeconds,
                allowInteractiveBind = allowInteractiveBind,
                randomIdProvider = { Random.nextInt(1, Int.MAX_VALUE) },
                clearCachedSession = { clearSession(sessionKey) },
                saveCachedSession = { savedId -> sessionPrefs.edit().putInt(sessionKey, savedId).apply() },
                onStage = onStage,
                writeAndAwait = { cmd, expectedCmd, expectedKey, timeoutMs ->
                    writeAndAwaitReply(
                        session = session,
                        services = services,
                        cmd = cmd,
                        expectedCmd = expectedCmd,
                        expectedKey = expectedKey,
                        timeoutMs = timeoutMs,
                    )
                },
            )
        }
    }

    private suspend fun writeAndAwaitReply(
        session: GattSession,
        services: List<android.bluetooth.BluetoothGattService>,
        cmd: GattWriteCommand,
        expectedCmd: Int,
        expectedKey: Int,
        timeoutMs: Long,
    ): SmFitDom3Driver.SmaFrame? {
        session.drainNotifications()
        val char = findCharacteristic(services, cmd)
            ?: throw IllegalStateException(
                "Characteristic ${cmd.characteristicUuid} not found in ${cmd.serviceUuid}",
            )
        session.writeCharacteristic(char, cmd.payload, cmd.withResponse)

        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return null
            val rawReply = session.awaitNotification(remainingMs) ?: return null
            val frame = SmFitDom3Driver.parseNotificationFrame(rawReply) ?: continue
            if (frame.matchesReply(expectedCmd, expectedKey)) {
                return frame
            }
        }
    }

    private suspend fun enableDriverNotifications(
        session: GattSession,
        services: List<android.bluetooth.BluetoothGattService>,
        driver: WatchDriver,
    ) {
        for (target in driver.notifyTargets) {
            val notifyChar = services
                .firstOrNull { it.uuid == target.serviceUuid }
                ?.getCharacteristic(target.characteristicUuid)
                ?: throw IllegalStateException(
                    "Notify characteristic ${target.characteristicUuid} not found in ${target.serviceUuid}",
                )
            session.enableNotifications(notifyChar)
        }
    }

    private suspend fun <T> withConnectedGatt(
        address: String,
        requestMtu: Boolean = false,
        block: suspend (GattSession) -> T,
    ): T {
        val adapter = bluetoothAdapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
        val device = adapter.getRemoteDevice(address)
        val session = GattSession()
        val gatt = device.connectGatt(context, false, session.callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IllegalStateException("Failed to open GATT connection")
        session.attach(gatt)

        return try {
            awaitWithTimeout(12_000L, "GATT connection timed out") { session.connected.await() }
            runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            if (requestMtu) {
                session.requestMtuAwait(247, timeoutMs = 1_500L)
            }
            block(session)
        } finally {
            closeGattSafely(
                isDisconnected = { session.disconnected.isCompleted },
                disconnect = { gatt.disconnect() },
                awaitDisconnected = { timeoutMs ->
                    withTimeoutOrNull(timeoutMs) { session.disconnected.await() }
                },
                close = { gatt.close() },
            )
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
        val disconnected = CompletableDeferred<Unit>()
        private val notifications = Channel<ByteArray>(capacity = Channel.UNLIMITED)

        @Volatile
        private var servicesDeferred: CompletableDeferred<List<android.bluetooth.BluetoothGattService>>? = null

        @Volatile
        private var readDeferred: CompletableDeferred<ByteArray?>? = null

        @Volatile
        private var writeDeferred: CompletableDeferred<Int>? = null

        @Volatile
        private var descriptorWriteDeferred: CompletableDeferred<Int>? = null

        @Volatile
        private var disconnectError: IllegalStateException? = null

        @Volatile
        private var mtuDeferred: CompletableDeferred<Int>? = null

        private fun checkConnected() {
            disconnectError?.let { throw it }
        }

        fun attach(bluetoothGatt: BluetoothGatt) {
            gatt = bluetoothGatt
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val err = IllegalStateException("GATT error (status=$status, state=$newState)")
                    disconnectError = err
                    if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        disconnected.complete(Unit)
                    }
                    if (!connected.isCompleted) connected.completeExceptionally(err)
                    servicesDeferred?.completeExceptionally(err)
                    readDeferred?.completeExceptionally(err)
                    writeDeferred?.completeExceptionally(err)
                    descriptorWriteDeferred?.completeExceptionally(err)
                    mtuDeferred?.completeExceptionally(err)
                    notifications.close(err)
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connected.complete(Unit)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val err = IllegalStateException("Disconnected (status=$status)")
                    disconnectError = err
                    disconnected.complete(Unit)
                    if (!connected.isCompleted) connected.completeExceptionally(err)
                    servicesDeferred?.completeExceptionally(err)
                    readDeferred?.completeExceptionally(err)
                    writeDeferred?.completeExceptionally(err)
                    descriptorWriteDeferred?.completeExceptionally(err)
                    mtuDeferred?.completeExceptionally(err)
                    notifications.close(err)
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                mtuDeferred?.complete(mtu)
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
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                characteristic.value?.let { notifications.trySend(it.copyOf()) }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                notifications.trySend(value.copyOf())
            }

            @Deprecated("Used on API < 33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    readDeferred?.complete(characteristic.value?.copyOf())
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
                    readDeferred?.complete(value.copyOf())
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

        fun drainNotifications() {
            while (notifications.tryReceive().isSuccess) {
                // Drop stale frames from prior operations.
            }
        }

        suspend fun awaitNotification(timeoutMs: Long): ByteArray? {
            return withTimeoutOrNull(timeoutMs) {
                notifications.receive()
            }
        }

        suspend fun requestMtuAwait(mtu: Int, timeoutMs: Long) {
            val deferred = registerPendingGattDeferred<Int>({ disconnectError }) { mtuDeferred = it }
            try {
                if (!runCatching { gatt.requestMtu(mtu) }.getOrDefault(false)) {
                    return
                }
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } finally {
                if (mtuDeferred === deferred) mtuDeferred = null
            }
        }

        suspend fun discoverServices(): List<android.bluetooth.BluetoothGattService> {
            val deferred = registerPendingGattDeferred<List<android.bluetooth.BluetoothGattService>>(
                { disconnectError },
            ) { servicesDeferred = it }
            try {
                if (!gatt.discoverServices()) {
                    throw IllegalStateException("discoverServices() returned false")
                }
                return awaitWithTimeout(10_000L, "Service discovery timed out") { deferred.await() }
            } finally {
                if (servicesDeferred === deferred) servicesDeferred = null
            }
        }

        suspend fun enableNotifications(char: BluetoothGattCharacteristic) {
            checkConnected()
            if (!gatt.setCharacteristicNotification(char, true)) {
                throw IllegalStateException("setCharacteristicNotification() returned false for ${char.uuid}")
            }
            val cccd = char.getDescriptor(CCCD_UUID)
                ?: throw IllegalStateException("CCCD descriptor missing for ${char.uuid}")
            val deferred = registerPendingGattDeferred<Int>({ disconnectError }) {
                descriptorWriteDeferred = it
            }
            try {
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
                val status = awaitWithTimeout(5_000L, "CCCD write timed out for ${char.uuid}") {
                    deferred.await()
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    throw IllegalStateException("CCCD write failed (status=$status) for ${char.uuid}")
                }
            } finally {
                if (descriptorWriteDeferred === deferred) descriptorWriteDeferred = null
            }
        }

        suspend fun readCharacteristic(char: BluetoothGattCharacteristic): ByteArray? {
            val deferred = registerPendingGattDeferred<ByteArray?>({ disconnectError }) {
                readDeferred = it
            }
            try {
                if (!gatt.readCharacteristic(char)) return null
                return withTimeoutOrNull(5_000L) { deferred.await() }
            } finally {
                if (readDeferred === deferred) readDeferred = null
            }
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
            val deferred = registerPendingGattDeferred<Int>({ disconnectError }) { writeDeferred = it }
            try {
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
                val status = awaitWithTimeout(5_000L, "GATT write timed out for ${char.uuid}") {
                    deferred.await()
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    throw IllegalStateException("GATT write failed (status=$status) for ${char.uuid}")
                }
            } finally {
                if (writeDeferred === deferred) writeDeferred = null
            }
        }
    }

    companion object {
        private const val SESSION_PREFS_NAME = "sm_fit_sessions"
        internal const val DISCONNECT_TIMEOUT_MS = 2_000L
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val processOperationMutex = Mutex()

        internal suspend fun <T> runWithExclusiveMutex(
            mutex: Mutex,
            waitForLock: Boolean,
            block: suspend () -> T,
        ): T {
            if (waitForLock) {
                return mutex.withLock { block() }
            }
            if (!mutex.tryLock()) {
                throw IllegalStateException("Another Bluetooth operation is already in progress")
            }
            return try {
                block()
            } finally {
                mutex.unlock()
            }
        }

        internal fun resolveTargetTime(
            actualNow: ZonedDateTime,
            timeZoneId: String?,
            offsetSeconds: Int,
        ): ZonedDateTime = if (timeZoneId.isNullOrBlank() && offsetSeconds == 0) {
            actualNow
        } else {
            applyTimePolicy(actualNow, timeZoneId, offsetSeconds)
        }
        internal suspend fun runOptionalGattStep(block: suspend () -> Unit) {
            try {
                block()
            } catch (_: TimeoutCancellationException) {
                // Optional GATT read/write must not fail the primary time sync.
            } catch (exc: CancellationException) {
                throw exc
            } catch (_: Exception) {
                // Optional GATT read/write must not fail the primary time sync.
            }
        }

        internal suspend fun closeGattSafely(
            isDisconnected: () -> Boolean,
            disconnect: () -> Unit,
            awaitDisconnected: suspend (timeoutMs: Long) -> Unit,
            close: () -> Unit,
            timeoutMs: Long = DISCONNECT_TIMEOUT_MS,
        ) {
            withContext(NonCancellable) {
                try {
                    if (!isDisconnected()) {
                        val disconnectStarted = runCatching { disconnect() }.isSuccess
                        if (disconnectStarted) {
                            runCatching { awaitDisconnected(timeoutMs) }
                        }
                    }
                } finally {
                    runCatching { close() }
                }
            }
        }

        internal fun requiresLocationForScan(sdkInt: Int): Boolean =
            sdkInt < Build.VERSION_CODES.S

        internal suspend fun <T : Any> awaitWithTimeout(
            timeoutMs: Long,
            timeoutMessage: String,
            block: suspend () -> T,
        ): T {
            return withTimeoutOrNull(timeoutMs) { block() }
                ?: throw IllegalStateException(timeoutMessage)
        }

        internal suspend fun readOptionalBatteryPercent(
            readBytes: suspend () -> ByteArray?,
        ): Int? {
            return try {
                readBytes()?.firstOrNull()?.toInt()?.and(0xFF)
            } catch (_: TimeoutCancellationException) {
                null
            } catch (exc: CancellationException) {
                throw exc
            } catch (_: Exception) {
                null
            }
        }

        internal fun mergeScanResult(
            existing: ScanResultItem?,
            address: String,
            name: String,
            rssi: Int,
            uuids: List<UUID>,
        ): ScanResultItem {
            val mergedName = if (name == "(unnamed)" && existing != null && existing.name != "(unnamed)") {
                existing.name
            } else {
                name
            }
            val mergedUuids = if (existing != null) {
                (existing.advertisedUuids + uuids).distinct()
            } else {
                uuids.distinct()
            }
            val match = DriverRegistry.bestMatch(mergedName, mergedUuids)
            return ScanResultItem(
                address = address,
                name = mergedName,
                rssi = rssi,
                advertisedUuids = mergedUuids,
                matchedDriverId = match?.id,
                matchedDriverName = match?.displayName,
                matchedConfidence = match?.confidence,
            )
        }

        internal fun <T> registerPendingGattDeferred(
            currentError: () -> IllegalStateException?,
            assign: (CompletableDeferred<T>?) -> Unit,
        ): CompletableDeferred<T> {
            currentError()?.let { throw it }
            val deferred = CompletableDeferred<T>()
            assign(deferred)
            currentError()?.let { err ->
                assign(null)
                deferred.completeExceptionally(err)
                throw err
            }
            return deferred
        }

        internal fun selectCtsWriteWithResponse(properties: Int): Boolean? = when {
            (properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 -> true
            (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 -> false
            else -> null
        }

        internal fun selectCtsLocalTimeWriteWithResponse(properties: Int): Boolean? =
            selectCtsWriteWithResponse(properties)

        internal fun resolveCommandWriteWithResponse(
            driver: WatchDriver,
            cmd: GattWriteCommand,
            characteristicProperties: Int,
        ): Boolean {
            if (
                driver is StandardCtsDriver &&
                cmd.serviceUuid == StandardCtsDriver.SERVICE_UUID &&
                cmd.characteristicUuid == StandardCtsDriver.CHAR_UUID
            ) {
                return selectCtsWriteWithResponse(characteristicProperties)
                    ?: throw IllegalStateException("CTS Current Time characteristic is not writable")
            }
            return cmd.withResponse
        }

        /**
         * Pure-Kotlin DOM 3 handshake and time-sync coordinator.
         * Propagates real disconnect/GATT exceptions without clearing the cached session ID;
         * only clears and falls back to IDENTITY on SESSION timeout (null) or NACK.
         */
        internal suspend fun runDom3HandshakeAndSync(
            driver: SmFitDom3Driver,
            cachedSessionId: Int?,
            nowProvider: () -> ZonedDateTime,
            randomIdProvider: () -> Int,
            clearCachedSession: () -> Unit,
            saveCachedSession: (Int) -> Unit,
            timeZoneId: String? = null,
            offsetSeconds: Int = 0,
            allowInteractiveBind: Boolean = true,
            onStage: (SyncStage) -> Unit = {},
            sleeper: suspend (Duration) -> Unit = { duration ->
                val millis = (duration.toNanos() + 999_999L) / 1_000_000L
                delay(if (duration.isZero) 0L else millis.coerceAtLeast(1L))
            },
            writeAndAwait: suspend (
                cmd: GattWriteCommand,
                expectedCmd: Int,
                expectedKey: Int,
                timeoutMs: Long,
            ) -> SmFitDom3Driver.SmaFrame?,
        ): ZonedDateTime {
            var activeSessionId = cachedSessionId
            if (activeSessionId != null) {
                val reply = writeAndAwait(
                    driver.buildSessionCommand(activeSessionId),
                    SmFitDom3Driver.CMD_SESSION_INT,
                    SmFitDom3Driver.KEY_SESSION_INT,
                    5_000L,
                )
                if (reply == null || reply.isNack) {
                    clearCachedSession()
                    activeSessionId = null
                }
            }

            if (activeSessionId == null) {
                if (!allowInteractiveBind) {
                    throw IllegalStateException("DOM 3 requires interactive pairing confirmation in the app")
                }
                onStage(SyncStage.CONFIRM_PAIRING)
                val randomId = randomIdProvider()
                val reply = writeAndAwait(
                    driver.buildIdentityCommand(randomId),
                    SmFitDom3Driver.CMD_SESSION_INT,
                    SmFitDom3Driver.KEY_IDENTITY_INT,
                    20_000L,
                ) ?: throw IllegalStateException(
                    "IDENTITY handshake timed out (confirm on watch if prompted)",
                )
                if (reply.isNack) {
                    throw IllegalStateException("IDENTITY handshake rejected (NACK)")
                }
                val savedId = SmFitDom3Driver.extractSessionId(reply, fallbackId = randomId)
                saveCachedSession(savedId)
            }

            val actualNow = nowProvider()
            val targetAtTz = resolveTargetTime(actualNow, timeZoneId, offsetSeconds)
            val (tzCmd, initialTimeCmd) = driver.buildSyncCommands(targetAtTz)
            onStage(SyncStage.WRITING_TIME)

            val tzReply = writeAndAwait(
                tzCmd,
                SmFitDom3Driver.CMD_SET_INT,
                SmFitDom3Driver.KEY_TIME_ZONE_INT,
                5_000L,
            ) ?: throw IllegalStateException("Watch did not acknowledge time zone command")
            if (tzReply.isNack) {
                throw IllegalStateException("Watch rejected time zone command (NACK)")
            }

            val actualAlignedAt = if (driver.alignToSecondBoundary) {
                val instant: Instant = alignToSecondBoundary(
                    nowProvider = { nowProvider().toInstant() },
                    sleeper = sleeper,
                )
                ZonedDateTime.ofInstant(instant, actualNow.zone)
            } else {
                actualNow
            }
            val targetTime = resolveTargetTime(actualAlignedAt, timeZoneId, offsetSeconds)
            val timeCmd = initialTimeCmd.copy(payload = driver.encodeTimePayload(targetTime))
            val timeReply = writeAndAwait(
                timeCmd,
                SmFitDom3Driver.CMD_SET_INT,
                SmFitDom3Driver.KEY_TIME_INT,
                5_000L,
            ) ?: throw IllegalStateException("Watch did not acknowledge time command")
            if (timeReply.isNack) {
                throw IllegalStateException("Watch rejected time command (NACK)")
            }

            return actualAlignedAt
        }
    }
}
