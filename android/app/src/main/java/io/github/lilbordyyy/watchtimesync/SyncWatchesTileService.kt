package io.github.lilbordyyy.watchtimesync

import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver

data class SyncWatchesTileState(
    val isAvailable: Boolean,
    val syncableCount: Int,
    val subtitle: String,
) {
    companion object {
        fun resolve(
            bluetoothReady: Boolean,
            savedWatches: List<SavedWatch>,
            driverLookup: (String) -> WatchDriver? = DriverRegistry::findById,
        ): SyncWatchesTileState {
            val syncableCount = savedWatches.count { watch ->
                watch.driverId?.let { driverLookup(it)?.canWriteSafely() } == true
            }
            return when {
                !bluetoothReady -> SyncWatchesTileState(false, syncableCount, "Bluetooth off")
                savedWatches.isEmpty() -> SyncWatchesTileState(false, 0, "No saved watches")
                syncableCount == 0 -> SyncWatchesTileState(false, 0, "No syncable watches")
                else -> SyncWatchesTileState(
                    true,
                    syncableCount,
                    if (syncableCount == 1) "1 watch ready" else "$syncableCount watches ready",
                )
            }
        }
    }
}

class SyncWatchesTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val state = SyncWatchesTileState.resolve(
            bluetoothReady = isBluetoothReady(),
            savedWatches = WatchStore(applicationContext).loadWatches(),
            driverLookup = DriverRegistry::findById,
        )
        tile.label = "Sync Watches"
        tile.subtitle = state.subtitle
        tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_sync_watches)
        tile.state = if (state.isAvailable) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        tile.updateTile()
    }

    private fun isBluetoothReady(): Boolean {
        return runCatching {
            (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
        }.getOrDefault(false)
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            val intent = MainActivity.createSyncAllIntent(this, fromNewTask = true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE_SYNC_ALL,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    companion object {
        private const val REQUEST_CODE_SYNC_ALL = 1001
    }
}
