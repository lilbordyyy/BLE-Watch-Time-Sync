package io.github.lilbordyyy.watchtimesync

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.github.lilbordyyy.watchtimesync.ble.BleManager
import io.github.lilbordyyy.watchtimesync.ble.CtsGattServerManager
import io.github.lilbordyyy.watchtimesync.ble.CtsServerController
import io.github.lilbordyyy.watchtimesync.ble.CtsServerStatus
import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.ble.ScanResultItem
import io.github.lilbordyyy.watchtimesync.ble.SyncStage
import io.github.lilbordyyy.watchtimesync.ble.SyncState
import io.github.lilbordyyy.watchtimesync.WatchDriftSample
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class MainUiState(
    val syncState: SyncState = SyncState.Idle,
    val savedWatches: List<SavedWatch> = emptyList(),
    val scanResults: List<ScanResultItem> = emptyList(),
    val inspectionReport: GattInspectionReport? = null,
    val ctsServerStatus: CtsServerStatus = CtsServerStatus(),
    val timezoneAlertsEnabled: Boolean = false,
)

internal interface WatchBleClient {
    fun isBluetoothReady(): Boolean
    fun isLocationReadyForScan(): Boolean
    fun clearSession(address: String)
    suspend fun scanDevices(onResult: (List<ScanResultItem>) -> Unit): List<ScanResultItem>
    suspend fun inspectDevice(address: String, fallbackName: String): GattInspectionReport
    suspend fun syncTime(
        address: String,
        driver: WatchDriver,
        onStage: (SyncStage) -> Unit,
    ): ZonedDateTime
    suspend fun syncTimeWithPolicy(
        address: String,
        driver: WatchDriver,
        nowProvider: () -> ZonedDateTime,
        onStage: (SyncStage) -> Unit,
        onDriftSample: (Double) -> Unit,
    ): ZonedDateTime = syncTime(address, driver, onStage)
}

internal interface WatchRepository {
    fun loadWatches(): List<SavedWatch>
    fun upsertWatch(watch: SavedWatch): List<SavedWatch>
    fun removeWatch(address: String): List<SavedWatch>
    fun markSynced(address: String, timestampIso: String): List<SavedWatch>
    fun updateStalenessReminder(address: String, days: Int?): List<SavedWatch>
    fun updateCompanionPresence(address: String, enabled: Boolean): List<SavedWatch>
    fun updateTimePolicy(address: String, timeZoneId: String?, offsetSeconds: Int): List<SavedWatch> =
        loadWatches()
    fun recordDriftSample(address: String, sample: WatchDriftSample): List<SavedWatch> =
        loadWatches()
}

interface SyncAutomationSettings {
    fun isTimezoneAlertsEnabled(): Boolean
    fun setTimezoneAlertsEnabled(enabled: Boolean)
}

private object NoopSyncAutomationSettings : SyncAutomationSettings {
    override fun isTimezoneAlertsEnabled(): Boolean = false
    override fun setTimezoneAlertsEnabled(enabled: Boolean) = Unit
}

private class BleManagerClient(private val bleManager: BleManager) : WatchBleClient {
    override fun isBluetoothReady(): Boolean = bleManager.isBluetoothReady()

    override fun isLocationReadyForScan(): Boolean = bleManager.isLocationReadyForScan()

    override fun clearSession(address: String) = bleManager.clearSession(address)

    override suspend fun scanDevices(
        onResult: (List<ScanResultItem>) -> Unit,
    ): List<ScanResultItem> = bleManager.scanDevices(onResult = onResult)

    override suspend fun inspectDevice(
        address: String,
        fallbackName: String,
    ): GattInspectionReport = bleManager.inspectDevice(address, fallbackName)

    override suspend fun syncTime(
        address: String,
        driver: WatchDriver,
        onStage: (SyncStage) -> Unit,
    ): ZonedDateTime = bleManager.syncTime(address, driver, onStage = onStage)

    override suspend fun syncTimeWithPolicy(
        address: String,
        driver: WatchDriver,
        nowProvider: () -> ZonedDateTime,
        onStage: (SyncStage) -> Unit,
        onDriftSample: (Double) -> Unit,
    ): ZonedDateTime = bleManager.syncTime(
        address,
        driver,
        nowProvider = nowProvider,
        onStage = onStage,
        onDriftSample = onDriftSample,
    )
}

private class WatchStoreRepository(private val watchStore: WatchStore) : WatchRepository {
    override fun loadWatches(): List<SavedWatch> = watchStore.loadWatches()

    override fun upsertWatch(watch: SavedWatch): List<SavedWatch> = watchStore.upsertWatch(watch)

    override fun removeWatch(address: String): List<SavedWatch> = watchStore.removeWatch(address)

    override fun markSynced(address: String, timestampIso: String): List<SavedWatch> =
        watchStore.markSynced(address, timestampIso)

    override fun updateStalenessReminder(address: String, days: Int?): List<SavedWatch> =
        watchStore.updateStalenessReminder(address, days)

    override fun updateCompanionPresence(address: String, enabled: Boolean): List<SavedWatch> =
        watchStore.updateCompanionPresence(address, enabled)

    override fun updateTimePolicy(
        address: String,
        timeZoneId: String?,
        offsetSeconds: Int,
    ): List<SavedWatch> = watchStore.updateTimePolicy(address, timeZoneId, offsetSeconds)

    override fun recordDriftSample(address: String, sample: WatchDriftSample): List<SavedWatch> =
        watchStore.recordDriftSample(address, sample)
}

private object NoopCtsServerController : CtsServerController {
    override val status: StateFlow<CtsServerStatus> = MutableStateFlow(CtsServerStatus())
    override fun start(advertise: Boolean) = Unit
    override fun stop() = Unit
    override fun pushTimeNotification() = Unit
    override fun onPermissionDenied() = Unit
    override fun setReferenceTimeInfoEnabled(enabled: Boolean) = Unit
}

/**
 * Retains BleManager, WatchStore, active BLE coroutines, and UI state across
 * Activity configuration changes so rotations never abort in-flight operations
 * or drop GATT inspection reports.
 */
class MainViewModel internal constructor(
    private val bleClient: WatchBleClient,
    private val watchRepository: WatchRepository,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val driverLookup: (String) -> WatchDriver? = DriverRegistry::findById,
    private val ctsServerController: CtsServerController = NoopCtsServerController,
    private val automationSettings: SyncAutomationSettings = NoopSyncAutomationSettings,
) : ViewModel() {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val storeMutex = Mutex()
    private var activeBleJob: Job? = null
    private lateinit var initialLoadJob: Job

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        _uiState.update { it.copy(timezoneAlertsEnabled = automationSettings.isTimezoneAlertsEnabled()) }
        scope.launch {
            ctsServerController.status.collect { status ->
                _uiState.update { it.copy(ctsServerStatus = status) }
            }
        }
        initialLoadJob = scope.launch {
            runStoreUpdate { watchRepository.loadWatches() }
        }
    }

    fun startScan() {
        if (activeBleJob?.isActive == true) return
        if (!bleClient.isBluetoothReady()) {
            _uiState.update { it.copy(syncState = SyncState.Error("Enable Bluetooth first")) }
            return
        }
        if (!bleClient.isLocationReadyForScan()) {
            _uiState.update {
                it.copy(syncState = SyncState.Error("Enable Location Services for BLE scan (Android 10-11)"))
            }
            return
        }
        _uiState.update { it.copy(syncState = SyncState.Scanning) }
        activeBleJob = scope.launch {
            try {
                val results = bleClient.scanDevices { live ->
                    _uiState.update { it.copy(scanResults = live) }
                }
                _uiState.update { it.copy(scanResults = results, syncState = SyncState.Idle) }
            } catch (exc: TimeoutCancellationException) {
                _uiState.update { it.copy(syncState = SyncState.Error(exc.message ?: "Scan timed out")) }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                _uiState.update { it.copy(syncState = SyncState.Error(exc.message ?: "Scan failed")) }
            }
        }
    }

    fun syncWatch(watch: SavedWatch) {
        if (activeBleJob?.isActive == true) return
        if (!bleClient.isBluetoothReady()) {
            _uiState.update { it.copy(syncState = SyncState.Error("Enable Bluetooth first")) }
            return
        }
        val driver = watch.driverId?.let { driverLookup(it) }
        if (driver == null) {
            _uiState.update { it.copy(syncState = SyncState.Error("Unsupported watch driver")) }
            return
        }
        if (!driver.canWriteSafely()) {
            _uiState.update { it.copy(syncState = SyncState.Error("Protocol pending capture")) }
            return
        }
        _uiState.update { it.copy(syncState = SyncState.Syncing(watch.name)) }
        activeBleJob = scope.launch {
            try {
                var preSyncDrift: Double? = null
                val previousSyncInstant = parseIsoInstantOrNull(watch.lastSyncedIso)
                val syncedAt = bleClient.syncTimeWithPolicy(
                    address = watch.address,
                    driver = driver,
                    nowProvider = { applyTimePolicy(ZonedDateTime.now(), watch.timeZoneId, watch.offsetSeconds) },
                    onStage = { stage ->
                        _uiState.update { it.copy(syncState = SyncState.Syncing(watch.name, stage)) }
                    },
                    onDriftSample = { drift -> preSyncDrift = drift },
                )
                val ts = syncedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                val driftSample = preSyncDrift?.let { drift ->
                    val elapsed = previousSyncInstant?.let {
                        Duration.between(it, syncedAt.toInstant()).seconds
                    }?.takeIf { it > 0L }
                    WatchDriftSample(
                        timestampIso = ts,
                        driftSeconds = drift,
                        elapsedSinceLastSyncSeconds = elapsed,
                    )
                }
                runStoreUpdate {
                    val synced = watchRepository.markSynced(watch.address, ts)
                    if (driftSample != null) {
                        watchRepository.recordDriftSample(watch.address, driftSample)
                    } else {
                        synced
                    }
                }
                _uiState.update { it.copy(syncState = SyncState.Synced(watch.name, ts, preSyncDrift)) }
            } catch (exc: TimeoutCancellationException) {
                _uiState.update { it.copy(syncState = SyncState.Error(exc.message ?: "Sync timed out")) }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                _uiState.update { it.copy(syncState = SyncState.Error(exc.message ?: "Sync failed")) }
            }
        }
    }

    fun syncAllWatches() {
        if (activeBleJob?.isActive == true) return
        if (!bleClient.isBluetoothReady()) {
            _uiState.update { it.copy(syncState = SyncState.Error("Enable Bluetooth first")) }
            return
        }
        activeBleJob = scope.launch {
            initialLoadJob.join()
            val savedWatches = _uiState.value.savedWatches
            val syncableWatches = savedWatches.mapNotNull { watch ->
                val driver = watch.driverId?.let { driverLookup(it) }
                if (driver?.canWriteSafely() == true) watch to driver else null
            }
            if (syncableWatches.isEmpty()) {
                _uiState.update { it.copy(syncState = SyncState.Error("No syncable saved watches")) }
                return@launch
            }

            var succeeded = 0
            var failed = 0
            val skipped = savedWatches.size - syncableWatches.size
            val syncableTotal = syncableWatches.size
            syncableWatches.forEachIndexed { index, (watch, driver) ->
                _uiState.update {
                    it.copy(
                        syncState = SyncState.Syncing(
                            target = watch.name,
                            batchIndex = index + 1,
                            batchTotal = syncableTotal,
                        ),
                    )
                }
                try {
                    var preSyncDrift: Double? = null
                    val previousSyncInstant = parseIsoInstantOrNull(watch.lastSyncedIso)
                    val syncedAt = bleClient.syncTimeWithPolicy(
                        address = watch.address,
                        driver = driver,
                        nowProvider = {
                            applyTimePolicy(ZonedDateTime.now(), watch.timeZoneId, watch.offsetSeconds)
                        },
                        onStage = { stage ->
                            _uiState.update {
                                it.copy(
                                    syncState = SyncState.Syncing(
                                        target = watch.name,
                                        stage = stage,
                                        batchIndex = index + 1,
                                        batchTotal = syncableTotal,
                                    ),
                                )
                            }
                        },
                        onDriftSample = { drift -> preSyncDrift = drift },
                    )
                    val timestamp = syncedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    val driftSample = preSyncDrift?.let { drift ->
                        val elapsed = previousSyncInstant?.let {
                            Duration.between(it, syncedAt.toInstant()).seconds
                        }?.takeIf { it > 0L }
                        WatchDriftSample(
                            timestampIso = timestamp,
                            driftSeconds = drift,
                            elapsedSinceLastSyncSeconds = elapsed,
                        )
                    }
                    runStoreUpdate {
                        val synced = watchRepository.markSynced(watch.address, timestamp)
                        if (driftSample != null) {
                            watchRepository.recordDriftSample(watch.address, driftSample)
                        } else {
                            synced
                        }
                    }
                    succeeded++
                } catch (_: TimeoutCancellationException) {
                    failed++
                } catch (exc: CancellationException) {
                    throw exc
                } catch (_: Exception) {
                    failed++
                }
            }
            _uiState.update {
                it.copy(
                    syncState = SyncState.BatchSynced(
                        succeeded = succeeded,
                        total = syncableTotal,
                        failed = failed,
                        skipped = skipped,
                    ),
                )
            }
        }
    }

    fun inspectWatch(watch: SavedWatch) {
        if (activeBleJob?.isActive == true) return
        if (!bleClient.isBluetoothReady()) {
            _uiState.update { it.copy(syncState = SyncState.Error("Enable Bluetooth first")) }
            return
        }
        _uiState.update { it.copy(syncState = SyncState.Connecting(watch.name)) }
        activeBleJob = scope.launch {
            try {
                val report = bleClient.inspectDevice(watch.address, watch.name)
                val updatedWatch = DriverRegistry.resolveSavedWatchFromInspection(watch, report)
                if (updatedWatch != null) {
                    runStoreUpdate { watchRepository.upsertWatch(updatedWatch) }
                }
                _uiState.update {
                    it.copy(
                        inspectionReport = report,
                        syncState = SyncState.Inspected(updatedWatch?.name ?: watch.name),
                    )
                }
            } catch (exc: TimeoutCancellationException) {
                _uiState.update { it.copy(syncState = SyncState.Error(exc.message ?: "Inspect timed out")) }
            } catch (exc: CancellationException) {
                throw exc
            } catch (exc: Exception) {
                _uiState.update { it.copy(syncState = SyncState.Error(exc.message ?: "Inspect failed")) }
            }
        }
    }

    fun saveDevice(item: ScanResultItem) {
        val watch = SavedWatch(
            address = item.address,
            name = item.name,
            driverId = item.matchedDriverId,
        )
        scope.launch {
            runStoreUpdate { watchRepository.upsertWatch(watch) }
        }
    }

    fun removeWatch(watch: SavedWatch) {
        if (activeBleJob?.isActive == true) return
        scope.launch {
            runStoreUpdate {
                bleClient.clearSession(watch.address)
                watchRepository.removeWatch(watch.address)
            }
        }
    }

    fun setTimezoneAlertsEnabled(enabled: Boolean) {
        scope.launch {
            withContext(ioDispatcher) {
                automationSettings.setTimezoneAlertsEnabled(enabled)
            }
            _uiState.update { it.copy(timezoneAlertsEnabled = enabled) }
        }
    }

    fun updateStalenessReminder(watch: SavedWatch, days: Int?) {
        scope.launch {
            runStoreUpdate {
                watchRepository.updateStalenessReminder(watch.address, days)
            }
        }
    }

    fun updateCompanionPresence(watch: SavedWatch, enabled: Boolean) {
        scope.launch {
            runStoreUpdate {
                watchRepository.updateCompanionPresence(watch.address, enabled)
            }
        }
    }

    fun notifyAutomationError(message: String) {
        _uiState.update { it.copy(syncState = SyncState.Error(message)) }
    }

    fun notifyReportCopied() {
        _uiState.update { it.copy(syncState = SyncState.Info("Copied GATT report")) }
    }

    fun dismissInspectionReport() {
        _uiState.update { it.copy(inspectionReport = null) }
    }

    fun startCtsServer(advertise: Boolean) {
        if (!bleClient.isBluetoothReady()) {
            _uiState.update {
                it.copy(
                    ctsServerStatus = CtsServerStatus(
                        isRunning = false,
                        isAdvertising = false,
                        statusMessage = "Enable Bluetooth first",
                        referenceTimeInfoEnabled = ctsServerController.status.value.referenceTimeInfoEnabled,
                    ),
                )
            }
            return
        }
        ctsServerController.start(advertise)
        _uiState.update { it.copy(ctsServerStatus = ctsServerController.status.value) }
    }

    fun stopCtsServer() {
        ctsServerController.stop()
        _uiState.update { it.copy(ctsServerStatus = ctsServerController.status.value) }
    }

    fun pushCtsTimeNotification() {
        ctsServerController.pushTimeNotification()
        _uiState.update { it.copy(ctsServerStatus = ctsServerController.status.value) }
    }

    fun onCtsServerPermissionDenied() {
        ctsServerController.onPermissionDenied()
        _uiState.update { it.copy(ctsServerStatus = ctsServerController.status.value) }
    }

    fun updateWatchTimePolicy(watch: SavedWatch, timeZoneId: String?, offsetSeconds: Int) {
        if (offsetSeconds !in -3_600..3_600) {
            _uiState.update { it.copy(syncState = SyncState.Error("Offset must be between -60 and +60 minutes")) }
            return
        }
        try {
            validateTimeZoneId(timeZoneId)
        } catch (exc: Exception) {
            _uiState.update { it.copy(syncState = SyncState.Error(exc.message ?: "Invalid timezone")) }
            return
        }
        scope.launch {
            runStoreUpdate {
                watchRepository.updateTimePolicy(
                    watch.address,
                    timeZoneId?.takeIf { it.isNotBlank() && !it.equals("system", ignoreCase = true) },
                    offsetSeconds,
                )
            }
        }
    }

    fun setCtsReferenceTimeInfoEnabled(enabled: Boolean) {
        ctsServerController.setReferenceTimeInfoEnabled(enabled)
        _uiState.update { it.copy(ctsServerStatus = ctsServerController.status.value) }
    }

    override fun onCleared() {
        ctsServerController.stop()
        scope.cancel()
        super.onCleared()
    }

    internal fun clearForTest() {
        onCleared()
    }

    private suspend fun runStoreUpdate(block: () -> List<SavedWatch>) {
        storeMutex.withLock {
            val updated = withContext(ioDispatcher) { block() }
            _uiState.update { it.copy(savedWatches = updated) }
        }
    }

    class Factory(private val appContext: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
                val context = appContext.applicationContext
                return MainViewModel(
                    bleClient = BleManagerClient(BleManager(context)),
                    watchRepository = WatchStoreRepository(WatchStore(context)),
                    ctsServerController = CtsGattServerManager(context),
                    automationSettings = SyncTriggerStore(context),
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }

    }
}
