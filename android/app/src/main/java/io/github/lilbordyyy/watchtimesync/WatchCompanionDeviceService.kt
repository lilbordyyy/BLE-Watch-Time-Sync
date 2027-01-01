package io.github.lilbordyyy.watchtimesync

import android.Manifest
import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import io.github.lilbordyyy.watchtimesync.ble.BleManager
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

@RequiresApi(Build.VERSION_CODES.S)
class WatchCompanionDeviceService : CompanionDeviceService() {
    private lateinit var scope: CoroutineScope
    private lateinit var watchStore: WatchStore
    private lateinit var triggerStore: SyncTriggerStore
    private lateinit var bleManager: BleManager
    private val syncingAddresses = ConcurrentHashMap.newKeySet<String>()

    override fun onCreate() {
        super.onCreate()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        watchStore = WatchStore(applicationContext)
        triggerStore = SyncTriggerStore(applicationContext)
        bleManager = BleManager(applicationContext)
    }

    @Suppress("DEPRECATION")
    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            syncIfAllowed(address)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        val address = associationInfo.deviceMacAddress?.toString() ?: return
        syncIfAllowed(address)
    }

    @Suppress("DEPRECATION")
    override fun onDeviceDisappeared(address: String) = Unit

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) = Unit

    private fun syncIfAllowed(address: String) {
        val normalizedAddress = address.uppercase()
        if (!hasBluetoothAccess()) return
        if (!syncingAddresses.add(normalizedAddress)) return
        scope.launch {
            try {
                val watch = watchStore.loadWatches().firstOrNull {
                    it.address.equals(normalizedAddress, ignoreCase = true) &&
                        it.companionPresenceEnabled
                } ?: return@launch
                val driver = watch.driverId?.let { DriverRegistry.findById(it) } ?: return@launch
                val now = Instant.now().epochSecond
                val timezoneChange = triggerStore.loadState().lastTimezoneChangeEpochSeconds
                val lastSynced = watch.lastSyncedIso?.toEpochSecondsOrNull()
                if (!evaluatePresenceAutoSync(
                        watch = watch,
                        driverCanWriteSafely = driver.canWriteSafely(),
                        nowEpochSeconds = now,
                        lastSyncedEpochSeconds = lastSynced,
                        lastTimezoneChangeEpochSeconds = timezoneChange,
                    )
                ) {
                    return@launch
                }
                syncWatchWithPolicy(
                    watch = watch,
                    driver = driver,
                    nowProvider = { ZonedDateTime.now() },
                    runSync = { addr, drv, nowProv, tzId, offSec, onDrift ->
                        bleManager.syncTime(
                            address = addr,
                            driver = drv,
                            nowProvider = nowProv,
                            timeZoneId = tzId,
                            offsetSeconds = offSec,
                            waitForLock = true,
                            allowInteractiveBind = false,
                            onDriftSample = onDrift,
                        )
                    },
                    persistSync = { addr, timestamp, sample ->
                        watchStore.markSynced(addr, timestamp, sample)
                    },
                )
                TimeChangeSyncReceiver.requestWidgetUpdate(applicationContext)
            } catch (exception: TimeoutCancellationException) {
                Log.w(TAG, "Presence-triggered watch sync timed out", exception)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e(TAG, "Presence-triggered watch sync failed", exception)
            } finally {
                syncingAddresses.remove(normalizedAddress)
            }
        }
    }

    private fun hasBluetoothAccess(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bluetoothManager?.adapter?.isEnabled == true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WatchPresenceSync"
    }
}
