package io.github.lilbordyyy.watchtimesync

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import io.github.lilbordyyy.watchtimesync.ui.MainScreen

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: MainViewModel
    private var hasPermissions by mutableStateOf(false)
    private var pendingSyncAll = false
    private var pendingCtsServerStart = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasPermissions = checkBlePermissions()
        if (pendingSyncAll) {
            if (hasPermissions) {
                pendingSyncAll = false
                viewModel.syncAllWatches()
            } else {
                pendingSyncAll = false
            }
        }
        if (pendingCtsServerStart) {
            pendingCtsServerStart = false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                viewModel.startCtsServer(advertise = true)
            } else if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                viewModel.startCtsServer(hasPermission(Manifest.permission.BLUETOOTH_ADVERTISE))
            } else {
                viewModel.onCtsServerPermissionDenied()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingSyncAll = savedInstanceState?.getBoolean(STATE_PENDING_SYNC_ALL) ?: false
        pendingCtsServerStart = savedInstanceState?.getBoolean(STATE_PENDING_CTS_SERVER_START) ?: false
        viewModel = ViewModelProvider(
            this,
            MainViewModel.Factory(applicationContext),
        ).get(MainViewModel::class.java)
        hasPermissions = checkBlePermissions()

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            LaunchedEffect(uiState.savedWatches) {
                requestTileUpdate()
            }
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                MainScreen(
                    hasPermissions = hasPermissions,
                    syncState = uiState.syncState,
                    savedWatches = uiState.savedWatches,
                    scanResults = uiState.scanResults,
                    inspectionReport = uiState.inspectionReport,
                    ctsServerStatus = uiState.ctsServerStatus,
                    onRequestPermissions = { requestBlePermissions() },
                    onScan = { viewModel.startScan() },
                    onSyncAll = { viewModel.syncAllWatches() },
                    onSaveDevice = { item -> viewModel.saveDevice(item) },
                    onSyncWatch = { watch -> viewModel.syncWatch(watch) },
                    onInspectWatch = { watch -> viewModel.inspectWatch(watch) },
                    onRemoveWatch = { watch -> viewModel.removeWatch(watch) },
                    onCopyReport = { reportText -> copyToClipboard(reportText) },
                    onDismissReport = { viewModel.dismissInspectionReport() },
                    onStartCtsServer = { requestCtsServerStart() },
                    onStopCtsServer = { viewModel.stopCtsServer() },
                    onPushCtsTimeNotification = { viewModel.pushCtsTimeNotification() },
                    onUpdateWatchTimePolicy = { watch, zoneId, offsetSeconds ->
                        viewModel.updateWatchTimePolicy(watch, zoneId, offsetSeconds)
                    },
                    onSetCtsReferenceTimeInfoEnabled = { enabled ->
                        viewModel.setCtsReferenceTimeInfoEnabled(enabled)
                    },
                )
            }
        }
        runCatching { SyncShortcuts.publish(this) }
        if (savedInstanceState == null && isSyncAllAction(intent?.action)) {
            handleSyncAllRequest()
        }
    }

    override fun onResume() {
        super.onResume()
        hasPermissions = checkBlePermissions()
        requestTileUpdate()
        continuePendingSyncAllIfReady()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            viewModel.stopCtsServer()
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isSyncAllAction(intent.action)) {
            handleSyncAllRequest()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_PENDING_SYNC_ALL, pendingSyncAll)
        outState.putBoolean(STATE_PENDING_CTS_SERVER_START, pendingCtsServerStart)
        super.onSaveInstanceState(outState)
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

    private fun requestCtsServerStart() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            viewModel.startCtsServer(advertise = true)
            return
        }
        val connectGranted = hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        val advertiseGranted = hasPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
        if (connectGranted && advertiseGranted) {
            viewModel.startCtsServer(advertise = true)
            return
        }
        pendingCtsServerStart = true
        val permissions = buildList {
            if (!connectGranted) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (!advertiseGranted) add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }.toTypedArray()
        permissionLauncher.launch(permissions)
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun handleSyncAllRequest() {
        pendingSyncAll = true
        hasPermissions = checkBlePermissions()
        continuePendingSyncAllIfReady()
        if (pendingSyncAll) {
            requestBlePermissions()
        }
    }

    private fun continuePendingSyncAllIfReady() {
        if (pendingSyncAll && hasPermissions) {
            pendingSyncAll = false
            viewModel.syncAllWatches()
        }
    }

    private fun requestTileUpdate() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, SyncWatchesTileService::class.java),
            )
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("GATT Report", text))
        viewModel.notifyReportCopied()
    }

    companion object {
        const val ACTION_SYNC_ALL = "io.github.lilbordyyy.watchtimesync.action.SYNC_ALL"
        private const val STATE_PENDING_SYNC_ALL = "pending_sync_all"
        private const val STATE_PENDING_CTS_SERVER_START = "pending_cts_server_start"

        fun isSyncAllAction(action: String?): Boolean = action == ACTION_SYNC_ALL

        fun createSyncAllIntent(context: Context, fromNewTask: Boolean = false): Intent {
            return Intent(context, MainActivity::class.java).apply {
                action = ACTION_SYNC_ALL
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (fromNewTask) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }
    }
}
