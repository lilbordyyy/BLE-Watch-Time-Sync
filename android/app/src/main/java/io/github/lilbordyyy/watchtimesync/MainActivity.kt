package io.github.lilbordyyy.watchtimesync

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.quicksettings.TileService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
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
import androidx.lifecycle.lifecycleScope
import io.github.lilbordyyy.watchtimesync.ui.MainScreen
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: MainViewModel
    private var hasPermissions by mutableStateOf(false)
    private var pendingSyncAll = false
    private var pendingCtsServerStart = false
    private var pendingCompanionWatchAddress: String? = null
    private var handledCompanionAssociationAddress: String? = null

    private val companionAssociationLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val fallbackAddress = pendingCompanionWatchAddress?.uppercase()
        pendingCompanionWatchAddress = null
        val address = extractAssociatedDeviceAddress(result.data) ?: fallbackAddress
        if (address == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (handledCompanionAssociationAddress == address) {
                handledCompanionAssociationAddress = null
                return@registerForActivityResult
            }
            handledCompanionAssociationAddress = address
            try {
                CompanionDeviceHelper.startObserving(this, address)
                viewModel.updateCompanionPresenceByAddress(address, true)
            } catch (exception: SecurityException) {
                viewModel.updateCompanionPresenceByAddress(address, false)
                viewModel.notifyAutomationError(exception.message ?: "Could not observe this watch")
            } catch (exception: IllegalArgumentException) {
                viewModel.updateCompanionPresenceByAddress(address, false)
                viewModel.notifyAutomationError(exception.message ?: "Watch association was not found")
            } catch (exception: IllegalStateException) {
                viewModel.updateCompanionPresenceByAddress(address, false)
                viewModel.notifyAutomationError(exception.message ?: "Companion presence is unavailable")
            }
        } else {
            handledCompanionAssociationAddress = null
            viewModel.updateCompanionPresenceByAddress(address, false)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {}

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
        pendingCompanionWatchAddress = savedInstanceState?.getString(STATE_PENDING_COMPANION_ADDRESS)
        viewModel = ViewModelProvider(
            this,
            MainViewModel.Factory(applicationContext),
        ).get(MainViewModel::class.java)
        hasPermissions = checkBlePermissions()

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            LaunchedEffect(uiState.savedWatches) {
                requestTileUpdate()
                TimeChangeSyncReceiver.requestWidgetUpdate(this@MainActivity)
            }
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                MainScreen(
                    hasPermissions = hasPermissions,
                    syncState = uiState.syncState,
                    savedWatches = uiState.savedWatches,
                    timezoneAlertsEnabled = uiState.timezoneAlertsEnabled,
                    companionPresenceAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        CompanionDeviceHelper.isSupported(this@MainActivity),
                    scanResults = uiState.scanResults,
                    inspectionReport = uiState.inspectionReport,
                    ctsServerStatus = uiState.ctsServerStatus,
                    onRequestPermissions = { requestBlePermissions() },
                    onScan = { viewModel.startScan() },
                    onSyncAll = { viewModel.syncAllWatches() },
                    onSaveDevice = { item -> viewModel.saveDevice(item) },
                    onSyncWatch = { watch -> viewModel.syncWatch(watch) },
                    onInspectWatch = { watch -> viewModel.inspectWatch(watch) },
                    onRemoveWatch = { watch ->
                        if (!viewModel.removeWatch(watch)) return@MainScreen
                        val appContext = applicationContext
                        lifecycleScope.launch(Dispatchers.IO) {
                            SyncTriggerStore(appContext).removeStalenessReminder(watch.address)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            try {
                                CompanionDeviceHelper.stopObserving(this, watch.address)
                            } catch (exception: SecurityException) {
                                viewModel.notifyAutomationError(
                                    exception.message ?: "Could not remove companion association",
                                )
                            } catch (exception: IllegalArgumentException) {
                                viewModel.notifyAutomationError(exception.message ?: "Could not remove companion association")
                            } catch (exception: IllegalStateException) {
                                viewModel.notifyAutomationError(exception.message ?: "Could not remove companion association")
                            }
                        }
                    },
                    onTimezoneAlertsChanged = { enabled ->
                        viewModel.setTimezoneAlertsEnabled(enabled)
                        if (enabled) requestNotificationPermissionIfNeeded()
                    },
                    onStalenessReminderChanged = { watch, days ->
                        viewModel.updateStalenessReminder(watch, days)
                        if (days != null) requestNotificationPermissionIfNeeded()
                    },
                    onCompanionPresenceChanged = { watch, enabled ->
                        changeCompanionPresence(watch, enabled)
                    },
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
        val appContext = applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            SyncNotificationHelper.checkAndNotifyStalenessReminders(appContext)
        }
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
        outState.putString(STATE_PENDING_COMPANION_ADDRESS, pendingCompanionWatchAddress)
        super.onSaveInstanceState(outState)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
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

    private fun changeCompanionPresence(watch: SavedWatch, enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val normalizedAddress = watch.address.uppercase()
        if (!enabled) {
            viewModel.updateCompanionPresenceByAddress(normalizedAddress, false)
            try {
                CompanionDeviceHelper.stopObserving(this, normalizedAddress)
            } catch (exception: SecurityException) {
                viewModel.notifyAutomationError(
                    exception.message ?: "Could not stop companion presence observation",
                )
            } catch (exception: IllegalArgumentException) {
                viewModel.notifyAutomationError(
                    exception.message ?: "Could not stop companion presence observation",
                )
            } catch (exception: IllegalStateException) {
                viewModel.notifyAutomationError(
                    exception.message ?: "Could not stop companion presence observation",
                )
            }
            return
        }
        if (!hasPermissions) {
            viewModel.updateCompanionPresenceByAddress(normalizedAddress, false)
            viewModel.notifyAutomationError("Grant Bluetooth permissions before associating a watch")
            return
        }
        if (pendingCompanionWatchAddress != null) {
            viewModel.notifyAutomationError("Another companion association is already in progress")
            return
        }
        handledCompanionAssociationAddress = null
        pendingCompanionWatchAddress = normalizedAddress
        try {
            CompanionDeviceHelper.associate(
                activity = this,
                watch = watch.copy(address = normalizedAddress),
                onChooserIntent = ::launchCompanionChooser,
                onAssociationFailure = { message ->
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        pendingCompanionWatchAddress = null
                        handledCompanionAssociationAddress = null
                        viewModel.updateCompanionPresenceByAddress(normalizedAddress, false)
                        viewModel.notifyAutomationError(message)
                    }
                },
                onAssociationCreated = { associationInfo ->
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        val associatedAddress = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            associationInfo.deviceMacAddress?.toString()?.uppercase()
                        } else {
                            null
                        } ?: normalizedAddress
                        if (pendingCompanionWatchAddress == normalizedAddress) {
                            pendingCompanionWatchAddress = null
                        }
                        if (handledCompanionAssociationAddress == associatedAddress) {
                            return@runOnUiThread
                        }
                        handledCompanionAssociationAddress = associatedAddress
                        try {
                            CompanionDeviceHelper.startObserving(this, associatedAddress)
                            viewModel.updateCompanionPresenceByAddress(associatedAddress, true)
                        } catch (exception: SecurityException) {
                            viewModel.updateCompanionPresenceByAddress(associatedAddress, false)
                            viewModel.notifyAutomationError(exception.message ?: "Could not observe this watch")
                        } catch (exception: IllegalArgumentException) {
                            viewModel.updateCompanionPresenceByAddress(associatedAddress, false)
                            viewModel.notifyAutomationError(exception.message ?: "Watch association was not found")
                        } catch (exception: IllegalStateException) {
                            viewModel.updateCompanionPresenceByAddress(associatedAddress, false)
                            viewModel.notifyAutomationError(exception.message ?: "Companion presence is unavailable")
                        }
                    }
                },
            )
        } catch (exception: SecurityException) {
            pendingCompanionWatchAddress = null
            viewModel.updateCompanionPresenceByAddress(normalizedAddress, false)
            viewModel.notifyAutomationError(exception.message ?: "Companion association was denied")
        } catch (exception: IllegalArgumentException) {
            pendingCompanionWatchAddress = null
            viewModel.updateCompanionPresenceByAddress(normalizedAddress, false)
            viewModel.notifyAutomationError(exception.message ?: "Companion association failed")
        }
    }

    @Suppress("DEPRECATION")
    private fun extractAssociatedDeviceAddress(data: Intent?): String? {
        if (data == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
                ?.deviceMacAddress
                ?.toString()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it.uppercase() }
        }
        val extra = data.getParcelableExtra<Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)
        val rawAddress = when (extra) {
            is ScanResult -> extra.device?.address
            is BluetoothDevice -> extra.address
            else -> null
        }
        return rawAddress?.takeIf { it.isNotBlank() }?.uppercase()
    }

    private fun launchCompanionChooser(sender: IntentSender) {
        runOnUiThread {
            companionAssociationLauncher.launch(IntentSenderRequest.Builder(sender).build())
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
        private const val STATE_PENDING_COMPANION_ADDRESS = "pending_companion_address"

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
