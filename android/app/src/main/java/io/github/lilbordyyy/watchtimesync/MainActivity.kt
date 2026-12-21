package io.github.lilbordyyy.watchtimesync

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import io.github.lilbordyyy.watchtimesync.ble.BleManager
import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.ble.ScanResultItem
import io.github.lilbordyyy.watchtimesync.ble.SyncState
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.ui.MainScreen
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private lateinit var bleManager: BleManager
    private lateinit var watchStore: WatchStore

    private var hasPermissions by mutableStateOf(false)
    private var syncState by mutableStateOf<SyncState>(SyncState.Idle)
    private var savedWatches by mutableStateOf<List<SavedWatch>>(emptyList())
    private var scanResults by mutableStateOf<List<ScanResultItem>>(emptyList())
    private var inspectionReport by mutableStateOf<GattInspectionReport?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasPermissions = checkBlePermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bleManager = BleManager(applicationContext)
        watchStore = WatchStore(applicationContext)
        hasPermissions = checkBlePermissions()
        savedWatches = watchStore.loadWatches()

        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                MainScreen(
                    hasPermissions = hasPermissions,
                    syncState = syncState,
                    savedWatches = savedWatches,
                    scanResults = scanResults,
                    inspectionReport = inspectionReport,
                    onRequestPermissions = { requestBlePermissions() },
                    onScan = { startScan() },
                    onSaveDevice = { item ->
                        val watch = SavedWatch(
                            address = item.address,
                            name = item.name,
                            driverId = item.matchedDriverId,
                        )
                        savedWatches = watchStore.upsertWatch(watch)
                    },
                    onSyncWatch = { watch -> syncWatch(watch) },
                    onInspectWatch = { watch -> inspectWatch(watch) },
                    onRemoveWatch = { watch -> savedWatches = watchStore.removeWatch(watch.address) },
                    onCopyReport = { reportText -> copyToClipboard(reportText) },
                    onDismissReport = { inspectionReport = null },
                )
            }
        }
    }

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }
    }

    private fun checkBlePermissions(): Boolean {
        return requiredPermissions().all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBlePermissions() {
        permissionLauncher.launch(requiredPermissions())
    }

    private fun startScan() {
        if (!bleManager.isBluetoothReady()) {
            syncState = SyncState.Error("Enable Bluetooth first")
            return
        }
        syncState = SyncState.Scanning
        lifecycleScope.launch {
            try {
                scanResults = bleManager.scanDevices { live -> scanResults = live }
                syncState = SyncState.Idle
            } catch (exc: Exception) {
                syncState = SyncState.Error(exc.message ?: "Scan failed")
            }
        }
    }

    private fun syncWatch(watch: SavedWatch) {
        val driver = watch.driverId?.let { DriverRegistry.findById(it) }
        if (driver == null || !driver.canWriteSafely()) {
            syncState = SyncState.Error("Protocol pending capture")
            return
        }
        syncState = SyncState.Connecting(watch.name)
        lifecycleScope.launch {
            try {
                val now = ZonedDateTime.now()
                bleManager.syncTime(watch.address, driver, now)
                val ts = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                savedWatches = watchStore.markSynced(watch.address, ts)
                syncState = SyncState.Synced(watch.name, ts)
            } catch (exc: Exception) {
                syncState = SyncState.Error(exc.message ?: "Sync failed")
            }
        }
    }

    private fun inspectWatch(watch: SavedWatch) {
        syncState = SyncState.Connecting(watch.name)
        lifecycleScope.launch {
            try {
                inspectionReport = bleManager.inspectDevice(watch.address, watch.name)
                syncState = SyncState.Inspected(watch.name)
            } catch (exc: Exception) {
                syncState = SyncState.Error(exc.message ?: "Inspect failed")
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("GATT Report", text))
        syncState = SyncState.Idle
    }
}
