package io.github.lilbordyyy.watchtimesync.ble

import io.github.lilbordyyy.watchtimesync.driver.DriverConfidence
import java.util.Locale
import java.util.UUID

val CTS_SERVICE_UUID: UUID = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
val BATTERY_LEVEL_CHAR_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

data class GattCharacteristicInfo(
    val uuid: UUID,
    val properties: List<String>,
    val descriptors: List<UUID>,
)

data class GattServiceInfo(
    val uuid: UUID,
    val characteristics: List<GattCharacteristicInfo>,
)

data class GattInspectionReport(
    val deviceName: String,
    val deviceAddress: String,
    val batteryPercent: Int?,
    val services: List<GattServiceInfo>,
) {
    val hasCtsService: Boolean
        get() = services.any { it.uuid == CTS_SERVICE_UUID }

    val hasBatteryService: Boolean
        get() = services.any { it.uuid == BATTERY_SERVICE_UUID }

    fun toShareableText(includeAddress: Boolean = false): String {
        val sb = StringBuilder()
        val shownAddress = if (includeAddress) deviceAddress else "REDACTED"
        sb.appendLine("Watch TimeSync GATT Report")
        sb.appendLine("Device: $deviceName")
        sb.appendLine("Address: $shownAddress")
        sb.appendLine("CTS (0x1805): ${if (hasCtsService) "YES" else "NO"}")
        sb.appendLine("Battery (0x180F): ${if (hasBatteryService) "YES" else "NO"}")
        if (batteryPercent != null) {
            sb.appendLine("Battery Level: $batteryPercent%")
        }
        sb.appendLine()
        for (service in services) {
            sb.appendLine("Service ${service.uuid.toString().lowercase(Locale.ROOT)}")
            for (char in service.characteristics) {
                val props = if (char.properties.isEmpty()) "none" else char.properties.joinToString(", ")
                sb.appendLine("  Char ${char.uuid.toString().lowercase(Locale.ROOT)} [$props]")
                for (desc in char.descriptors) {
                    sb.appendLine("    Desc ${desc.toString().lowercase(Locale.ROOT)}")
                }
            }
        }
        return sb.toString().trimEnd()
    }
}

data class SavedWatch(
    val address: String,
    val name: String,
    val driverId: String?,
    val lastSyncedIso: String? = null,
)

data class ScanResultItem(
    val address: String,
    val name: String,
    val rssi: Int,
    val advertisedUuids: List<UUID>,
    val matchedDriverId: String?,
    val matchedDriverName: String?,
    val matchedConfidence: DriverConfidence?,
)

sealed class SyncState(val message: String) {
    data object Idle : SyncState("Idle")
    data object Scanning : SyncState("Scanning...")
    data class Connecting(val target: String) : SyncState("Connecting to $target...")
    data class Synced(val target: String, val timestampIso: String) : SyncState("Synced $target")
    data class Inspected(val target: String) : SyncState("Inspected $target")
    data class Info(val text: String) : SyncState(text)
    data class Error(val reason: String) : SyncState("Error: $reason")
}
