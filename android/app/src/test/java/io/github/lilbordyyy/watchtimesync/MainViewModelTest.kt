@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.CtsServerController
import io.github.lilbordyyy.watchtimesync.ble.CtsServerStatus
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.ble.ScanResultItem
import io.github.lilbordyyy.watchtimesync.ble.SyncStage
import io.github.lilbordyyy.watchtimesync.ble.SyncState
import io.github.lilbordyyy.watchtimesync.WatchDriftSample
import io.github.lilbordyyy.watchtimesync.driver.DriverConfidence
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.coroutines.CoroutineContext

class MainViewModelTest {
    private val fakeAddress1 = "AA:BB:CC:DD:EE:01"
    private val fakeAddress2 = "AA:BB:CC:DD:EE:02"

    private class TaggingDispatcher(
        private val tag: String,
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            delegate.dispatch(
                context,
                Runnable {
                    val previous = currentTag.get()
                    currentTag.set(tag)
                    try {
                        block.run()
                    } finally {
                        currentTag.set(previous)
                    }
                },
            )
        }

        companion object {
            val currentTag: ThreadLocal<String?> = ThreadLocal()
        }
    }

    private class FakeWatchRepository(
        initialWatches: List<SavedWatch> = emptyList(),
    ) : WatchRepository {
        private val watches = initialWatches.toMutableList()
        val callDispatchTags = mutableListOf<Pair<String, String?>>()

        override fun loadWatches(): List<SavedWatch> {
            callDispatchTags += "loadWatches" to TaggingDispatcher.currentTag.get()
            return watches.toList()
        }

        override fun upsertWatch(watch: SavedWatch): List<SavedWatch> {
            callDispatchTags += "upsertWatch" to TaggingDispatcher.currentTag.get()
            val idx = watches.indexOfFirst { it.address.equals(watch.address, ignoreCase = true) }
            if (idx >= 0) {
                watches[idx] = watch
            } else {
                watches += watch
            }
            return watches.toList()
        }

        override fun removeWatch(address: String): List<SavedWatch> {
            callDispatchTags += "removeWatch" to TaggingDispatcher.currentTag.get()
            watches.removeAll { it.address.equals(address, ignoreCase = true) }
            return watches.toList()
        }

        override fun markSynced(
            address: String,
            timestampIso: String,
            driftSample: WatchDriftSample?,
        ): List<SavedWatch> {
            callDispatchTags += "markSynced" to TaggingDispatcher.currentTag.get()
            for (i in watches.indices) {
                if (watches[i].address.equals(address, ignoreCase = true)) {
                    watches[i] = watches[i].copy(
                        lastSyncedIso = timestampIso,
                        driftHistory = if (driftSample != null) {
                            watches[i].driftHistory + driftSample
                        } else {
                            watches[i].driftHistory
                        },
                    )
                }
            }
            return watches.toList()
        }

        override fun updateStalenessReminder(address: String, days: Int?): List<SavedWatch> {
            for (i in watches.indices) {
                if (watches[i].address.equals(address, ignoreCase = true)) {
                    watches[i] = watches[i].copy(stalenessReminderDays = days)
                }
            }
            return watches.toList()
        }

        override fun updateCompanionPresence(address: String, enabled: Boolean): List<SavedWatch> {
            for (i in watches.indices) {
                if (watches[i].address.equals(address, ignoreCase = true)) {
                    watches[i] = watches[i].copy(companionPresenceEnabled = enabled)
                }
            }
            return watches.toList()
        }

        override fun updateTimePolicy(
            address: String,
            timeZoneId: String?,
            offsetSeconds: Int,
        ): List<SavedWatch> {
            callDispatchTags += "updateTimePolicy" to TaggingDispatcher.currentTag.get()
            for (i in watches.indices) {
                if (watches[i].address.equals(address, ignoreCase = true)) {
                    watches[i] = watches[i].copy(timeZoneId = timeZoneId, offsetSeconds = offsetSeconds)
                }
            }
            return watches.toList()
        }

        override fun recordDriftSample(address: String, sample: WatchDriftSample): List<SavedWatch> {
            callDispatchTags += "recordDriftSample" to TaggingDispatcher.currentTag.get()
            for (i in watches.indices) {
                if (watches[i].address.equals(address, ignoreCase = true)) {
                    watches[i] = watches[i].copy(driftHistory = watches[i].driftHistory + sample)
                }
            }
            return watches.toList()
        }
    }

    private class FakeBleClient : WatchBleClient {
        var bluetoothReady: Boolean = true
        var locationReady: Boolean = true
        val clearedSessions = mutableListOf<String>()

        var scanHandler: suspend ((List<ScanResultItem>) -> Unit) -> List<ScanResultItem> = { emptyList() }
        var inspectHandler: suspend (String, String) -> GattInspectionReport = { addr, name ->
            GattInspectionReport(
                deviceName = name,
                deviceAddress = addr,
                batteryPercent = 88,
                services = emptyList(),
            )
        }

        var syncHandler: suspend (String, WatchDriver) -> ZonedDateTime = { _, _ ->
            ZonedDateTime.of(2026, 5, 13, 12, 0, 0, 0, ZoneOffset.UTC)
        }
        var stagesToEmit: List<SyncStage> = emptyList()
        var stageObserver: ((SyncStage) -> Unit)? = null
        val syncCalls = mutableListOf<String>()
        var driftToEmit: Double? = null
        val policyTimes = mutableListOf<ZonedDateTime>()

        override fun isBluetoothReady(): Boolean = bluetoothReady
        override fun isLocationReadyForScan(): Boolean = locationReady
        override fun clearSession(address: String) {
            clearedSessions += address
        }

        override suspend fun scanDevices(
            onResult: (List<ScanResultItem>) -> Unit,
        ): List<ScanResultItem> = scanHandler(onResult)

        override suspend fun inspectDevice(
            address: String,
            fallbackName: String,
        ): GattInspectionReport = inspectHandler(address, fallbackName)

        override suspend fun syncTime(
            address: String,
            driver: WatchDriver,
            onStage: (SyncStage) -> Unit,
        ): ZonedDateTime {
            syncCalls += address
            stagesToEmit.forEach { stage ->
                onStage(stage)
                stageObserver?.invoke(stage)
            }
            return syncHandler(address, driver)
        }

        override suspend fun syncTimeWithPolicy(
            address: String,
            driver: WatchDriver,
            nowProvider: () -> ZonedDateTime,
            timeZoneId: String?,
            offsetSeconds: Int,
            onStage: (SyncStage) -> Unit,
            onDriftSample: (Double) -> Unit,
        ): ZonedDateTime {
            syncCalls += address
            policyTimes += applyTimePolicy(nowProvider(), timeZoneId, offsetSeconds)
            stagesToEmit.forEach { stage ->
                onStage(stage)
                stageObserver?.invoke(stage)
            }
            driftToEmit?.let(onDriftSample)
            return syncHandler(address, driver)
        }
    }

    private class FakeCtsServerController : CtsServerController {
        override val status = MutableStateFlow(CtsServerStatus())
        val starts = mutableListOf<Boolean>()
        var stops = 0
        var pushes = 0
        var permissionDenials = 0
        val referenceInfoChanges = mutableListOf<Boolean>()

        override fun start(advertise: Boolean) {
            starts += advertise
            status.value = CtsServerStatus(
                isRunning = true,
                isAdvertising = advertise,
                statusMessage = if (advertise) "Running and advertising" else "Running",
            )
        }

        override fun stop() {
            stops++
            status.value = CtsServerStatus()
        }

        override fun pushTimeNotification() {
            pushes++
        }

        override fun onPermissionDenied() {
            permissionDenials++
            status.value = CtsServerStatus(
                isRunning = false,
                isAdvertising = false,
                statusMessage = "Bluetooth Connect permission denied",
            )
        }

        override fun setReferenceTimeInfoEnabled(enabled: Boolean) {
            referenceInfoChanges += enabled
            status.value = status.value.copy(referenceTimeInfoEnabled = enabled)
        }
    }

    private class FakeSyncAutomationSettings(
        var enabled: Boolean = false,
    ) : SyncAutomationSettings {
        override fun isTimezoneAlertsEnabled(): Boolean = enabled
        override fun setTimezoneAlertsEnabled(enabled: Boolean) {
            this.enabled = enabled
        }
    }

    private class PendingDriver : WatchDriver {
        override val id: String = "pending_watch"
        override val displayName: String = "Pending Watch"
        override val confidence: DriverConfidence = DriverConfidence.PENDING
        override val serviceUuids: List<UUID> = emptyList()
        override fun matchScore(name: String?, advertisedUuids: List<UUID>): Int = 0
        override fun encodeTimePayload(now: ZonedDateTime): ByteArray = throw UnsupportedOperationException()
        override fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand> =
            throw UnsupportedOperationException()
    }

    @Test
    fun storeOperationsRunOnIoDispatcherWithoutRacingInitialLoad() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val main = TaggingDispatcher("MAIN", base)
        val io = TaggingDispatcher("IO", base)

        val existing = SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2")
        val repo = FakeWatchRepository(initialWatches = listOf(existing))
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = main, ioDispatcher = io)

        // Trigger saveDevice immediately before initial load has even executed.
        val newItem = ScanResultItem(
            address = fakeAddress2,
            name = "Swiss DOM 3",
            rssi = -55,
            advertisedUuids = emptyList(),
            matchedDriverId = "sm_fit_dom3",
            matchedDriverName = "Swiss Military DOM 3 (SM Fit Pro)",
            matchedConfidence = DriverConfidence.VERIFIED,
        )
        vm.saveDevice(newItem)
        advanceUntilIdle()

        assertEquals(2, vm.uiState.value.savedWatches.size)
        assertEquals(listOf(fakeAddress1, fakeAddress2), vm.uiState.value.savedWatches.map { it.address })

        vm.syncWatch(existing)
        advanceUntilIdle()
        assertEquals("2026-05-13T12:00:00Z", vm.uiState.value.savedWatches.first().lastSyncedIso)

        vm.removeWatch(existing)
        advanceUntilIdle()

        assertEquals(listOf(fakeAddress2), vm.uiState.value.savedWatches.map { it.address })
        assertEquals(listOf(fakeAddress1), ble.clearedSessions)

        assertEquals(
            listOf("loadWatches", "upsertWatch", "markSynced", "removeWatch"),
            repo.callDispatchTags.map { it.first },
        )
        assertTrue(
            "Expected all store operations on IO dispatcher, got ${repo.callDispatchTags}",
            repo.callDispatchTags.all { (_, tag) -> tag == "IO" },
        )
        vm.clearForTest()
    }

    @Test
    fun scanTransitionsThroughLiveUpdatesIdleAndGuards() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val repo = FakeWatchRepository()
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = base, ioDispatcher = base)
        advanceUntilIdle()

        ble.bluetoothReady = false
        vm.startScan()
        assertEquals(SyncState.Error("Enable Bluetooth first"), vm.uiState.value.syncState)

        ble.bluetoothReady = true
        ble.locationReady = false
        vm.startScan()
        assertEquals(
            SyncState.Error("Enable Location Services for BLE scan (Android 10-11)"),
            vm.uiState.value.syncState,
        )

        ble.locationReady = true
        val gate = CompletableDeferred<Unit>()
        val foundItem = ScanResultItem(
            address = fakeAddress1,
            name = "TANK T2",
            rssi = -60,
            advertisedUuids = emptyList(),
            matchedDriverId = "kospet_tank_t2",
            matchedDriverName = "Kospet Tank T2",
            matchedConfidence = DriverConfidence.VERIFIED,
        )
        ble.scanHandler = { onResult ->
            onResult(listOf(foundItem))
            gate.await()
            listOf(foundItem)
        }

        vm.startScan()
        runCurrent()
        assertEquals(SyncState.Scanning, vm.uiState.value.syncState)
        assertEquals(listOf(foundItem), vm.uiState.value.scanResults)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(SyncState.Idle, vm.uiState.value.syncState)
        assertEquals(listOf(foundItem), vm.uiState.value.scanResults)

        ble.scanHandler = { throw IllegalStateException("BLE scan failed (code=2)") }
        vm.startScan()
        advanceUntilIdle()
        assertEquals(SyncState.Error("BLE scan failed (code=2)"), vm.uiState.value.syncState)
        vm.clearForTest()
    }

    @Test
    fun syncHandlesSuccessGuardsTimeoutsAndErrors() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val tankWatch = SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2")
        val unmatchedWatch = SavedWatch(fakeAddress2, "Mystery", null)
        val pendingWatch = SavedWatch(fakeAddress2, "Pending", "pending_watch")

        val repo = FakeWatchRepository(initialWatches = listOf(tankWatch))
        val ble = FakeBleClient()
        val vm = MainViewModel(
            bleClient = ble,
            watchRepository = repo,
            mainDispatcher = base,
            ioDispatcher = base,
            driverLookup = { id ->
                if (id == "pending_watch") PendingDriver() else DriverRegistry.findById(id)
            },
        )
        advanceUntilIdle()

        ble.bluetoothReady = false
        vm.syncWatch(tankWatch)
        assertEquals(SyncState.Error("Enable Bluetooth first"), vm.uiState.value.syncState)
        ble.bluetoothReady = true

        vm.syncWatch(unmatchedWatch)
        assertEquals(SyncState.Error("Unsupported watch driver"), vm.uiState.value.syncState)

        vm.syncWatch(pendingWatch)
        assertEquals(SyncState.Error("Protocol pending capture"), vm.uiState.value.syncState)

        val syncedTime = ZonedDateTime.of(2026, 5, 13, 12, 30, 0, 0, ZoneOffset.UTC)
        ble.syncHandler = { _, _ -> syncedTime }
        vm.syncWatch(tankWatch)
        advanceUntilIdle()

        assertEquals(SyncState.Synced("TANK T2", "2026-05-13T12:30:00Z"), vm.uiState.value.syncState)
        assertEquals("2026-05-13T12:30:00Z", vm.uiState.value.savedWatches.first().lastSyncedIso)

        // TimeoutCancellationException must transition to Error, never freeze in Connecting.
        ble.syncHandler = { _, _ ->
            withTimeout(50L) {
                delay(500L)
                syncedTime
            }
        }
        vm.syncWatch(tankWatch)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.syncState is SyncState.Error)

        ble.syncHandler = { _, _ -> throw IllegalStateException("GATT write failed (status=133)") }
        vm.syncWatch(tankWatch)
        advanceUntilIdle()
        assertEquals(SyncState.Error("GATT write failed (status=133)"), vm.uiState.value.syncState)
        vm.clearForTest()
    }

    @Test
    fun inspectRetainsReportHandlesCopyDismissAndErrors() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watch = SavedWatch(fakeAddress1, "Swiss DOM 3", "sm_fit_dom3")
        val repo = FakeWatchRepository(initialWatches = listOf(watch))
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = base, ioDispatcher = base)
        advanceUntilIdle()

        ble.bluetoothReady = false
        vm.inspectWatch(watch)
        assertEquals(SyncState.Error("Enable Bluetooth first"), vm.uiState.value.syncState)
        ble.bluetoothReady = true

        val report = GattInspectionReport(
            deviceName = "Swiss DOM 3",
            deviceAddress = fakeAddress1,
            batteryPercent = 91,
            services = emptyList(),
        )
        ble.inspectHandler = { _, _ -> report }

        vm.inspectWatch(watch)
        advanceUntilIdle()
        assertEquals(report, vm.uiState.value.inspectionReport)
        assertEquals(SyncState.Inspected("Swiss DOM 3"), vm.uiState.value.syncState)

        vm.notifyReportCopied()
        assertEquals(SyncState.Info("Copied GATT report"), vm.uiState.value.syncState)
        assertEquals(report, vm.uiState.value.inspectionReport)

        vm.dismissInspectionReport()
        assertNull(vm.uiState.value.inspectionReport)

        ble.inspectHandler = { _, _ ->
            withTimeout(50L) {
                delay(500L)
                report
            }
        }
        vm.inspectWatch(watch)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.syncState is SyncState.Error)
        vm.clearForTest()
    }

    @Test
    fun inspectResolvesAndPersistsUnnamedWatchButDoesNotRewriteMatchedWatch() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val main = TaggingDispatcher("MAIN", base)
        val io = TaggingDispatcher("IO", base)
        val unnamedWatch = SavedWatch(fakeAddress1, "(unnamed)", null)
        val alreadyMatchedWatch = SavedWatch(fakeAddress2, "My Tank", "kospet_tank_t2")
        val repo = FakeWatchRepository(initialWatches = listOf(unnamedWatch, alreadyMatchedWatch))
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = main, ioDispatcher = io)
        advanceUntilIdle()

        val tankReport = GattInspectionReport(
            deviceName = "TANK T2",
            deviceAddress = fakeAddress1,
            batteryPercent = 85,
            services = emptyList(),
        )
        ble.inspectHandler = { address, _ ->
            if (address == fakeAddress1) {
                tankReport
            } else {
                GattInspectionReport(
                    deviceName = "Other Name",
                    deviceAddress = address,
                    batteryPercent = null,
                    services = emptyList(),
                )
            }
        }

        val resolvedWatch = SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2")
        vm.inspectWatch(unnamedWatch)
        advanceUntilIdle()

        assertEquals(listOf(resolvedWatch, alreadyMatchedWatch), vm.uiState.value.savedWatches)
        assertEquals(tankReport, vm.uiState.value.inspectionReport)
        assertEquals(SyncState.Inspected("TANK T2"), vm.uiState.value.syncState)
        assertEquals(
            listOf("IO"),
            repo.callDispatchTags.filter { it.first == "upsertWatch" }.map { it.second },
        )

        vm.inspectWatch(alreadyMatchedWatch)
        advanceUntilIdle()

        assertEquals(SyncState.Inspected(alreadyMatchedWatch.name), vm.uiState.value.syncState)
        assertEquals(1, repo.callDispatchTags.count { it.first == "upsertWatch" })
        vm.clearForTest()
    }

    @Test
    fun singleSyncForwardsStagesToSyncState() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watch = SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2")
        val repo = FakeWatchRepository(listOf(watch))
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = base, ioDispatcher = base)
        advanceUntilIdle()

        ble.stagesToEmit = listOf(
            SyncStage.CONNECTING,
            SyncStage.ENABLING_NOTIFICATIONS,
            SyncStage.WRITING_TIME,
        )
        val observedStages = mutableListOf<SyncState>()
        ble.stageObserver = { stage -> observedStages += vm.uiState.value.syncState }

        vm.syncWatch(watch)
        advanceUntilIdle()

        assertEquals(
            listOf(
                SyncState.Syncing(watch.name, SyncStage.CONNECTING),
                SyncState.Syncing(watch.name, SyncStage.ENABLING_NOTIFICATIONS),
                SyncState.Syncing(watch.name, SyncStage.WRITING_TIME),
            ),
            observedStages,
        )
        assertEquals(SyncState.Synced(watch.name, "2026-05-13T12:00:00Z"), vm.uiState.value.syncState)
        vm.clearForTest()
    }

    @Test
    fun syncAllSucceedsAndPersistsEachWatchWithBatchProgressAndStages() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watches = listOf(
            SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2"),
            SavedWatch(fakeAddress2, "CTS watch", "cts"),
        )
        val repo = FakeWatchRepository(watches)
        val ble = FakeBleClient()
        ble.stagesToEmit = listOf(SyncStage.CONNECTING, SyncStage.WRITING_TIME)
        val vm = MainViewModel(ble, repo, mainDispatcher = base, ioDispatcher = base)
        val observedStates = mutableListOf<SyncState>()
        ble.stageObserver = { observedStates += vm.uiState.value.syncState }
        advanceUntilIdle()

        vm.syncAllWatches()
        advanceUntilIdle()

        assertEquals(
            listOf(
                SyncState.Syncing("TANK T2", SyncStage.CONNECTING, batchIndex = 1, batchTotal = 2),
                SyncState.Syncing("TANK T2", SyncStage.WRITING_TIME, batchIndex = 1, batchTotal = 2),
                SyncState.Syncing("CTS watch", SyncStage.CONNECTING, batchIndex = 2, batchTotal = 2),
                SyncState.Syncing("CTS watch", SyncStage.WRITING_TIME, batchIndex = 2, batchTotal = 2),
            ),
            observedStates,
        )
        assertEquals(SyncState.BatchSynced(2, 2, 0), vm.uiState.value.syncState)
        assertEquals("Synced 2/2", vm.uiState.value.syncState.message)
        assertEquals(watches.map { it.address }, ble.syncCalls)
        assertTrue(vm.uiState.value.savedWatches.all { it.lastSyncedIso == "2026-05-13T12:00:00Z" })
        vm.clearForTest()
    }

    @Test
    fun syncAllContinuesAfterTimeoutAndWatchFailure() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watches = listOf(
            SavedWatch(fakeAddress1, "First", "kospet_tank_t2"),
            SavedWatch(fakeAddress2, "Second", "cts"),
            SavedWatch("AA:BB:CC:DD:EE:03", "Third", "kospet_tank_t2"),
        )
        val repo = FakeWatchRepository(watches)
        val ble = FakeBleClient()
        ble.syncHandler = { address, _ ->
            when (address) {
                fakeAddress1 -> withTimeout(50L) {
                    delay(500L)
                    ZonedDateTime.of(2026, 5, 13, 12, 0, 0, 0, ZoneOffset.UTC)
                }
                fakeAddress2 -> throw IllegalStateException("GATT write failed")
                else -> ZonedDateTime.of(2026, 5, 13, 12, 0, 0, 0, ZoneOffset.UTC)
            }
        }
        val vm = MainViewModel(ble, repo, mainDispatcher = base, ioDispatcher = base)
        advanceUntilIdle()

        vm.syncAllWatches()
        advanceUntilIdle()

        assertEquals(SyncState.BatchSynced(1, 3, 2), vm.uiState.value.syncState)
        assertEquals(watches.map { it.address }, ble.syncCalls)
        assertEquals("2026-05-13T12:00:00Z", vm.uiState.value.savedWatches.last().lastSyncedIso)
        vm.clearForTest()
    }

    @Test
    fun syncAllSkipsPendingAndUnmatchedWatches() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watches = listOf(
            SavedWatch(fakeAddress1, "Safe", "kospet_tank_t2"),
            SavedWatch(fakeAddress2, "Pending", "pending_watch"),
            SavedWatch("AA:BB:CC:DD:EE:03", "Mystery", null),
        )
        val repo = FakeWatchRepository(watches)
        val ble = FakeBleClient()
        val vm = MainViewModel(
            ble,
            repo,
            mainDispatcher = base,
            ioDispatcher = base,
            driverLookup = { id ->
                if (id == "pending_watch") PendingDriver() else DriverRegistry.findById(id)
            },
        )
        advanceUntilIdle()

        vm.syncAllWatches()
        advanceUntilIdle()

        assertEquals(SyncState.BatchSynced(1, 1, 0, skipped = 2), vm.uiState.value.syncState)
        assertEquals("Synced 1/1 (2 skipped)", vm.uiState.value.syncState.message)
        assertEquals(listOf(fakeAddress1), ble.syncCalls)
        vm.clearForTest()
    }

    @Test
    fun syncAllWaitsForInitialSavedWatchLoad() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val io = StandardTestDispatcher()
        val watch = SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2")
        val repo = FakeWatchRepository(listOf(watch))
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = main, ioDispatcher = io)
        runCurrent()

        vm.syncAllWatches()
        runCurrent()
        assertTrue(ble.syncCalls.isEmpty())

        io.scheduler.advanceUntilIdle()
        advanceUntilIdle()
        io.scheduler.advanceUntilIdle()
        advanceUntilIdle()
        assertEquals(listOf(fakeAddress1), ble.syncCalls)
        assertEquals(SyncState.BatchSynced(1, 1, 0), vm.uiState.value.syncState)
        assertEquals("2026-05-13T12:00:00Z", vm.uiState.value.savedWatches.first().lastSyncedIso)
        vm.clearForTest()
    }

    @Test
    fun syncAllErrorsWhenBluetoothOffOrNoWatchIsSyncable() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val repo = FakeWatchRepository(
            listOf(
                SavedWatch(fakeAddress1, "Pending", "pending_watch"),
                SavedWatch(fakeAddress2, "Mystery", null),
            ),
        )
        val ble = FakeBleClient()
        val vm = MainViewModel(
            ble,
            repo,
            mainDispatcher = base,
            ioDispatcher = base,
            driverLookup = { if (it == "pending_watch") PendingDriver() else DriverRegistry.findById(it) },
        )
        advanceUntilIdle()

        ble.bluetoothReady = false
        vm.syncAllWatches()
        assertEquals(SyncState.Error("Enable Bluetooth first"), vm.uiState.value.syncState)
        ble.bluetoothReady = true
        vm.syncAllWatches()
        advanceUntilIdle()
        assertEquals(SyncState.Error("No syncable saved watches"), vm.uiState.value.syncState)
        assertTrue(ble.syncCalls.isEmpty())
        vm.clearForTest()
    }

    @Test
    fun inFlightBleOperationBlocksConcurrentStartAndCancelsOnlyOnCleared() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watch = SavedWatch(fakeAddress1, "Swiss DOM 3", "sm_fit_dom3")
        val repo = FakeWatchRepository(initialWatches = listOf(watch))
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = base, ioDispatcher = base)
        advanceUntilIdle()

        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        var scanCalls = 0
        ble.syncHandler = { _, _ ->
            entered.complete(Unit)
            try {
                delay(20_000L)
                ZonedDateTime.of(2026, 5, 13, 12, 0, 0, 0, ZoneOffset.UTC)
            } catch (exc: CancellationException) {
                cancelled = true
                throw exc
            }
        }
        ble.scanHandler = {
            scanCalls++
            emptyList()
        }

        vm.syncWatch(watch)
        runCurrent()
        assertTrue(entered.isCompleted)
        assertEquals(SyncState.Syncing("Swiss DOM 3"), vm.uiState.value.syncState)

        // Concurrent scan attempt while sync is active must be ignored without clobbering state.
        vm.startScan()
        runCurrent()
        assertEquals(0, scanCalls)
        assertEquals(SyncState.Syncing("Swiss DOM 3"), vm.uiState.value.syncState)

        // Removing a watch while a BLE operation is active must return false.
        assertFalse(vm.removeWatch(watch))
        assertEquals(listOf(watch), vm.uiState.value.savedWatches)

        // ViewModel.onCleared() cancels the active BLE job cleanly.
        vm.clearForTest()
        advanceUntilIdle()
        assertTrue(cancelled)
    }

    @Test
    fun removeWatchReturnsTrueWhenIdle() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watch = SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2")
        val repo = FakeWatchRepository(initialWatches = listOf(watch))
        val ble = FakeBleClient()
        val vm = MainViewModel(ble, repo, mainDispatcher = base, ioDispatcher = base)
        advanceUntilIdle()

        assertTrue(vm.removeWatch(watch))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.savedWatches.isEmpty())
        vm.clearForTest()
    }

    @Test
    fun ctsServerLifecycleIsForwardedAndStoppedWhenViewModelClears() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val ble = FakeBleClient()
        val ctsServer = FakeCtsServerController()
        val vm = MainViewModel(
            bleClient = ble,
            watchRepository = FakeWatchRepository(),
            mainDispatcher = base,
            ioDispatcher = base,
            ctsServerController = ctsServer,
        )
        advanceUntilIdle()

        ble.bluetoothReady = false
        vm.startCtsServer(advertise = true)
        assertTrue(ctsServer.starts.isEmpty())
        assertEquals("Enable Bluetooth first", vm.uiState.value.ctsServerStatus.statusMessage)
        ble.bluetoothReady = true

        vm.startCtsServer(advertise = false)
        runCurrent()
        assertEquals(listOf(false), ctsServer.starts)
        assertTrue(vm.uiState.value.ctsServerStatus.isRunning)
        assertEquals(false, vm.uiState.value.ctsServerStatus.isAdvertising)

        vm.pushCtsTimeNotification()
        assertEquals(1, ctsServer.pushes)
        vm.onCtsServerPermissionDenied()
        assertEquals(1, ctsServer.permissionDenials)
        assertEquals("Bluetooth Connect permission denied", vm.uiState.value.ctsServerStatus.statusMessage)

        vm.clearForTest()
        assertEquals(1, ctsServer.stops)
    }

    @Test
    fun automationSettingsAndPerWatchPreferencesFlowThroughTheViewModel() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watch = SavedWatch(fakeAddress1, "TANK T2", "kospet_tank_t2")
        val repository = FakeWatchRepository(listOf(watch))
        val settings = FakeSyncAutomationSettings(enabled = true)
        val vm = MainViewModel(
            bleClient = FakeBleClient(),
            watchRepository = repository,
            mainDispatcher = base,
            ioDispatcher = base,
            automationSettings = settings,
        )
        advanceUntilIdle()
        assertTrue(vm.uiState.value.timezoneAlertsEnabled)

        vm.setTimezoneAlertsEnabled(false)
        vm.updateStalenessReminder(watch, 7)
        vm.updateCompanionPresence(watch, true)
        advanceUntilIdle()

        assertFalse(settings.enabled)
        assertFalse(vm.uiState.value.timezoneAlertsEnabled)
        assertEquals(7, vm.uiState.value.savedWatches.single().stalenessReminderDays)
        assertTrue(vm.uiState.value.savedWatches.single().companionPresenceEnabled)

        vm.updateStalenessReminder(watch, null)
        vm.updateCompanionPresence(watch, false)
        advanceUntilIdle()
        assertNull(vm.uiState.value.savedWatches.single().stalenessReminderDays)
        assertFalse(vm.uiState.value.savedWatches.single().companionPresenceEnabled)
        vm.clearForTest()
    }

    @Test
    fun perWatchPolicyIsAppliedForSyncAllAndDriftIsRecorded() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val first = SavedWatch(
            fakeAddress1,
            "Kospet",
            "kospet_tank_t2",
            lastSyncedIso = "2026-05-11T12:00:00Z",
            timeZoneId = "UTC",
            offsetSeconds = 120,
        )
        val second = SavedWatch(
            fakeAddress2,
            "DOM 3",
            "sm_fit_dom3",
            timeZoneId = "Asia/Tokyo",
            offsetSeconds = -60,
        )
        val repo = FakeWatchRepository(listOf(first, second))
        val ble = FakeBleClient().apply { driftToEmit = 4.2 }
        val cts = FakeCtsServerController()
        val vm = MainViewModel(
            ble,
            repo,
            mainDispatcher = base,
            ioDispatcher = base,
            ctsServerController = cts,
        )
        advanceUntilIdle()

        vm.syncWatch(first)
        advanceUntilIdle()
        assertEquals("UTC", ble.policyTimes.single().zone.id)
        val recordedSample = vm.uiState.value.savedWatches.first().driftHistory.single()
        assertEquals(4.2, recordedSample.driftSeconds, 0.001)
        assertEquals(172_800L, recordedSample.elapsedSinceLastSyncSeconds)
        assertEquals("Synced Kospet (+4.2s fast)", vm.uiState.value.syncState.message)

        vm.syncAllWatches()
        advanceUntilIdle()
        assertEquals(listOf("UTC", "UTC", "Asia/Tokyo"), ble.policyTimes.map { it.zone.id })

        vm.updateWatchTimePolicy(first, "Europe/Paris", 3_600)
        advanceUntilIdle()
        assertEquals("Europe/Paris", vm.uiState.value.savedWatches.first().timeZoneId)
        assertEquals(3_600, vm.uiState.value.savedWatches.first().offsetSeconds)

        vm.setCtsReferenceTimeInfoEnabled(true)
        assertEquals(listOf(true), cts.referenceInfoChanges)
        assertTrue(vm.uiState.value.ctsServerStatus.referenceTimeInfoEnabled)
        vm.clearForTest()
    }

    @Test
    fun companionPresenceUpdateByAddressNormalizesAndHandlesEmptyInitialList() = runTest {
        val base = StandardTestDispatcher(testScheduler)
        val watch = SavedWatch(fakeAddress1.uppercase(), "TANK T2", "kospet_tank_t2")
        val repo = FakeWatchRepository(listOf(watch))
        val vm = MainViewModel(FakeBleClient(), repo, mainDispatcher = base, ioDispatcher = base)
        // Call immediately before initialLoadJob populates uiState.savedWatches
        vm.updateCompanionPresenceByAddress(fakeAddress1.lowercase(), true)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.savedWatches.single().companionPresenceEnabled)

        // Cancel / startObserving failure rolls back by address
        vm.updateCompanionPresenceByAddress(fakeAddress1.lowercase(), false)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.savedWatches.single().companionPresenceEnabled)
        vm.clearForTest()
    }
}
