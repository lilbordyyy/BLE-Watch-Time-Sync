package io.github.lilbordyyy.watchtimesync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.ble.ScanResultItem
import io.github.lilbordyyy.watchtimesync.ble.SyncState
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry

@Composable
fun MainScreen(
    hasPermissions: Boolean,
    syncState: SyncState,
    savedWatches: List<SavedWatch>,
    scanResults: List<ScanResultItem>,
    inspectionReport: GattInspectionReport?,
    onRequestPermissions: () -> Unit,
    onScan: () -> Unit,
    onSyncAll: () -> Unit,
    onSaveDevice: (ScanResultItem) -> Unit,
    onSyncWatch: (SavedWatch) -> Unit,
    onInspectWatch: (SavedWatch) -> Unit,
    onRemoveWatch: (SavedWatch) -> Unit,
    onCopyReport: (String) -> Unit,
    onDismissReport: () -> Unit,
) {
    val isBusy = syncState.isBusy
    val syncableWatchCount = savedWatches.count { watch ->
        watch.driverId?.let { DriverRegistry.findById(it)?.canWriteSafely() } == true
    }

    Scaffold { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "Watch TimeSync",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = "Status: ${syncState.message}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!hasPermissions) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Bluetooth permissions are required to scan and inspect watches.",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Button(onClick = onRequestPermissions) {
                                Text("Grant Permissions")
                            }
                        }
                    }
                }
            }

            item {
                Button(
                    onClick = onScan,
                    enabled = hasPermissions && !isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (syncState is SyncState.Scanning) "Scanning..." else "Scan Nearby Watches")
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Saved Watches",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = onSyncAll,
                        enabled = hasPermissions && syncableWatchCount >= 2 && !isBusy,
                    ) {
                        Text(
                            text = "Sync All",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            if (savedWatches.isEmpty()) {
                item {
                    Text(
                        text = "No saved watches yet. Scan to add one.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(savedWatches, key = { "saved-${it.address}" }) { watch ->
                    val driver = watch.driverId?.let { DriverRegistry.findById(it) }
                    val canSync = driver?.canWriteSafely() == true
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = watch.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = { onRemoveWatch(watch) },
                                    enabled = !isBusy,
                                ) {
                                    Text(
                                        text = "Remove",
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                            Text(
                                text = if (driver != null) {
                                    "${driver.displayName} [${driver.confidence.badgeText}]"
                                } else {
                                    "Unmatched driver"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (watch.lastSyncedIso != null) {
                                Text(
                                    text = "Last synced: ${watch.lastSyncedIso}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = { onSyncWatch(watch) },
                                    enabled = hasPermissions && canSync && !isBusy,
                                ) {
                                    Text(
                                        text = when {
                                            driver == null -> "Unsupported"
                                            canSync -> "Sync Time"
                                            else -> "Protocol pending"
                                        },
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onInspectWatch(watch) },
                                    enabled = hasPermissions && !isBusy,
                                ) {
                                    Text(
                                        text = "Inspect",
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                HorizontalDivider()
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Scan Results",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            if (scanResults.isEmpty()) {
                item {
                    Text(
                        text = "No BLE devices listed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(scanResults, key = { "scan-${it.address}" }) { item ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = item.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = "RSSI: ${item.rssi} dBm",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (item.matchedDriverName != null && item.matchedConfidence != null) {
                                    Text(
                                        text = "Match: ${item.matchedDriverName} [${item.matchedConfidence.badgeText}]",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            OutlinedButton(onClick = { onSaveDevice(item) }) {
                                Text(
                                    text = "Save",
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (inspectionReport != null) {
        val shareText = inspectionReport.toShareableText(includeAddress = false)
        AlertDialog(
            onDismissRequest = onDismissReport,
            title = { Text("GATT Inspector: ${inspectionReport.deviceName}") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = shareText,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
            confirmButton = {
                Button(onClick = { onCopyReport(shareText) }) {
                    Text("Copy Report")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissReport) {
                    Text("Close")
                }
            },
        )
    }
}
