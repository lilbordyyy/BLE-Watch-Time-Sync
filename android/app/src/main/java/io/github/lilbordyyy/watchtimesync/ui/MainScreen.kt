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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.CtsServerStatus
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.ble.ScanResultItem
import io.github.lilbordyyy.watchtimesync.ble.SyncState
import io.github.lilbordyyy.watchtimesync.estimateDriftRateSecondsPerDay
import io.github.lilbordyyy.watchtimesync.formatDrift
import io.github.lilbordyyy.watchtimesync.formatOffsetInput
import io.github.lilbordyyy.watchtimesync.formatRelativeSyncAge
import io.github.lilbordyyy.watchtimesync.formatTimePolicySummary
import io.github.lilbordyyy.watchtimesync.parseOffsetSecondsInput
import io.github.lilbordyyy.watchtimesync.validateTimeZoneId
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import java.time.Instant

@Composable
fun MainScreen(
    hasPermissions: Boolean,
    syncState: SyncState,
    savedWatches: List<SavedWatch>,
    timezoneAlertsEnabled: Boolean,
    companionPresenceAvailable: Boolean,
    scanResults: List<ScanResultItem>,
    inspectionReport: GattInspectionReport?,
    ctsServerStatus: CtsServerStatus,
    onRequestPermissions: () -> Unit,
    onScan: () -> Unit,
    onSyncAll: () -> Unit,
    onSaveDevice: (ScanResultItem) -> Unit,
    onSyncWatch: (SavedWatch) -> Unit,
    onInspectWatch: (SavedWatch) -> Unit,
    onRemoveWatch: (SavedWatch) -> Unit,
    onTimezoneAlertsChanged: (Boolean) -> Unit,
    onStalenessReminderChanged: (SavedWatch, Int?) -> Unit,
    onCompanionPresenceChanged: (SavedWatch, Boolean) -> Unit,
    onCopyReport: (String) -> Unit,
    onDismissReport: () -> Unit,
    onStartCtsServer: () -> Unit,
    onStopCtsServer: () -> Unit,
    onPushCtsTimeNotification: () -> Unit,
    onUpdateWatchTimePolicy: (SavedWatch, String?, Int) -> Unit,
    onSetCtsReferenceTimeInfoEnabled: (Boolean) -> Unit,
) {
    var ctsServerExpanded by rememberSaveable { mutableStateOf(false) }
    var automationExpanded by rememberSaveable { mutableStateOf(false) }
    var editingWatchAddress by rememberSaveable { mutableStateOf<String?>(null) }
    val editingWatch = editingWatchAddress?.let { address ->
        savedWatches.firstOrNull { it.address.equals(address, ignoreCase = true) }
    }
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
                                Text("Grant Permissions", maxLines = 1, softWrap = false)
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
                    Text(
                        text = if (syncState is SyncState.Scanning) "Scanning..." else "Scan Nearby Watches",
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "CTS Time Server (0x1805)",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { ctsServerExpanded = !ctsServerExpanded }) {
                                Text(
                                    text = if (ctsServerExpanded) "Hide" else "Show",
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        Text(
                            text = if (ctsServerStatus.isRunning) "Active" else "Inactive",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (ctsServerExpanded) {
                            Text(
                                text = "Foreground only. Advertising is optional.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = ctsServerStatus.statusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Connected watches: ${ctsServerStatus.connectedDeviceCount}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = "Subscribed watches: ${ctsServerStatus.subscribedDeviceCount}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Serve Reference Time Info (0x2A14)",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = ctsServerStatus.referenceTimeInfoEnabled,
                                    onCheckedChange = onSetCtsReferenceTimeInfoEnabled,
                                )
                            }
                            Text(
                                text = "Last served: ${ctsServerStatus.lastServedIso ?: "Never"}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        if (ctsServerStatus.isRunning) onStopCtsServer() else onStartCtsServer()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = if (ctsServerStatus.isRunning) "Stop Server" else "Start Server",
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onPushCtsTimeNotification,
                                    enabled = ctsServerStatus.isRunning &&
                                        ctsServerStatus.subscribedDeviceCount > 0,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = "Push Time Notification",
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
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Sync Automation and Reminders",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { automationExpanded = !automationExpanded }) {
                                Text(
                                    text = if (automationExpanded) "Hide" else "Show",
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        if (automationExpanded) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Time zone and daylight-saving alerts",
                                    modifier = Modifier.weight(1f),
                                    maxLines = 2,
                                )
                                Switch(
                                    checked = timezoneAlertsEnabled,
                                    onCheckedChange = onTimezoneAlertsChanged,
                                )
                            }
                            Text(
                                text = "Periodic background checks run via the Home Screen widget (~6h), plus time-change and app-open checks.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Remind me when a saved watch has not synced for:",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            savedWatches.forEach { watch ->
                                val canSyncWatch =
                                    watch.driverId?.let { DriverRegistry.findById(it)?.canWriteSafely() } == true
                                val reminderDaysText = watch.stalenessReminderDays?.let { "$it days" } ?: "Off"
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(text = watch.name, style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        text = "Current: $reminderDaysText",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceEvenly,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        listOf(null, 7, 14, 30).forEach { days ->
                                            TextButton(
                                                onClick = { onStalenessReminderChanged(watch, days) },
                                                enabled = if (days == null) {
                                                    canSyncWatch || watch.stalenessReminderDays != null
                                                } else {
                                                    canSyncWatch
                                                },
                                            ) {
                                                Text(
                                                    text = when (days) {
                                                        null -> "Off"
                                                        else -> "${days}d"
                                                    },
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            }
                                        }
                                    }
                                    if (companionPresenceAvailable) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "Companion presence auto-sync",
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                            Switch(
                                                checked = watch.companionPresenceEnabled,
                                                enabled = companionPresenceAvailable && hasPermissions && canSyncWatch,
                                                onCheckedChange = { enabled ->
                                                    onCompanionPresenceChanged(watch, enabled)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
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
                            Text(
                                text = "Last synced: ${
                                    formatRelativeSyncAge(watch.lastSyncedIso, Instant.now().epochSecond)
                                }",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = formatTimePolicySummary(watch.timeZoneId, watch.offsetSeconds),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            watch.driftHistory.lastOrNull()?.let { sample ->
                                Text(
                                    text = buildString {
                                        append("Drift: ")
                                        append(formatDrift(sample.driftSeconds))
                                        estimateDriftRateSecondsPerDay(watch.driftHistory)?.let { rate ->
                                            append(" · ")
                                            append(String.format(java.util.Locale.ROOT, "Rate: %+.1f s/day", rate))
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { editingWatchAddress = watch.address },
                                    enabled = !isBusy,
                                ) {
                                    Text("Edit Policy", maxLines = 1, softWrap = false)
                                }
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
                    Text("Copy Report", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissReport) {
                    Text("Close", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    editingWatch?.let { watch ->
        TimePolicyDialog(
            watch = watch,
            onDismiss = { editingWatchAddress = null },
            onSave = { zoneId, offsetSeconds ->
                onUpdateWatchTimePolicy(watch, zoneId, offsetSeconds)
                editingWatchAddress = null
            },
        )
    }
}

@Composable
private fun TimePolicyDialog(
    watch: SavedWatch,
    onDismiss: () -> Unit,
    onSave: (String?, Int) -> Unit,
) {
    var zone by rememberSaveable(watch.address) {
        mutableStateOf(watch.timeZoneId?.takeIf { it.isNotBlank() } ?: "system")
    }
    var offsetInput by rememberSaveable(watch.address) {
        mutableStateOf(formatOffsetInput(watch.offsetSeconds))
    }
    var validationMessage by rememberSaveable(watch.address) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Time policy: ${watch.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = zone,
                    onValueChange = { zone = it },
                    label = { Text("Timezone (system, IANA, or UTC offset)") },
                    singleLine = true,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { zone = "system" }) {
                        Text("System", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(onClick = { zone = "UTC" }) {
                        Text("UTC", maxLines = 1, softWrap = false)
                    }
                }
                OutlinedTextField(
                    value = offsetInput,
                    onValueChange = { offsetInput = it },
                    label = { Text("Offset (-60m..+60m or seconds, e.g. +5m, +90s)") },
                    singleLine = true,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { offsetInput = "-5m" }) {
                        Text("-5m", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(onClick = { offsetInput = "0s" }) {
                        Text("0s", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(onClick = { offsetInput = "+5m" }) {
                        Text("+5m", maxLines = 1, softWrap = false)
                    }
                }
                validationMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsedOffset = parseOffsetSecondsInput(offsetInput)
                    val normalizedZone = zone.trim().takeUnless {
                        it.isBlank() || it.equals("system", ignoreCase = true)
                    }
                    validationMessage = when {
                        parsedOffset == null ->
                            "Offset must be between -60m and +60m (-3600s..+3600s)"
                        runCatching { validateTimeZoneId(normalizedZone) }.isFailure ->
                            "Enter a valid IANA timezone or UTC offset"
                        else -> null
                    }
                    if (validationMessage == null) onSave(normalizedZone, parsedOffset!!)
                },
            ) {
                Text("Save", maxLines = 1, softWrap = false)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", maxLines = 1, softWrap = false)
            }
        },
    )
}
