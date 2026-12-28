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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import io.github.lilbordyyy.watchtimesync.ui.MainScreen

class MainActivity : ComponentActivity() {
    private lateinit var viewModel: MainViewModel
    private var hasPermissions by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasPermissions = checkBlePermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(
            this,
            MainViewModel.Factory(applicationContext),
        ).get(MainViewModel::class.java)
        hasPermissions = checkBlePermissions()

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                MainScreen(
                    hasPermissions = hasPermissions,
                    syncState = uiState.syncState,
                    savedWatches = uiState.savedWatches,
                    scanResults = uiState.scanResults,
                    inspectionReport = uiState.inspectionReport,
                    onRequestPermissions = { requestBlePermissions() },
                    onScan = { viewModel.startScan() },
                    onSaveDevice = { item -> viewModel.saveDevice(item) },
                    onSyncWatch = { watch -> viewModel.syncWatch(watch) },
                    onInspectWatch = { watch -> viewModel.inspectWatch(watch) },
                    onRemoveWatch = { watch -> viewModel.removeWatch(watch) },
                    onCopyReport = { reportText -> copyToClipboard(reportText) },
                    onDismissReport = { viewModel.dismissInspectionReport() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hasPermissions = checkBlePermissions()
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

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("GATT Report", text))
        viewModel.notifyReportCopied()
    }
}
