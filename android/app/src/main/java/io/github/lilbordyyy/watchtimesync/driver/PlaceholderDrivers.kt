package io.github.lilbordyyy.watchtimesync.driver

import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID

class KospetT2Driver : WatchDriver {
    override val id: String = "kospet_tank_t2"
    override val displayName: String = "Kospet Tank T2"
    override val confidence: DriverConfidence = DriverConfidence.PENDING
    override val serviceUuids: List<UUID> = listOf(ADVERTISED_SERVICE_UUID)

    /**
     * Match only on Tank T2 name or its observed scan advertisement UUID (0x5536).
     * Never match solely on Battery (0x180F) or Realtek DFU UUIDs to avoid false positives.
     */
    override fun matchScore(name: String?, advertisedUuids: List<UUID>): Int {
        var score = 0
        val upperName = name?.uppercase(Locale.ROOT).orEmpty()
        if (upperName.contains("TANK T2") || upperName.contains("TANK_T2")) {
            score += 80
        }
        if (advertisedUuids.any { it == ADVERTISED_SERVICE_UUID || it.toString().lowercase(Locale.ROOT).contains("5536") }) {
            score += 40
        }
        return score
    }

    override fun encodeTimePayload(now: ZonedDateTime): ByteArray {
        throw UnsupportedOperationException("Protocol pending capture")
    }

    override fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand> {
        throw UnsupportedOperationException("Protocol pending capture")
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("00005536-0000-1000-8000-00805f9b34fb")
        val ADVERTISED_SERVICE_UUID: UUID = SERVICE_UUID

        // Verified candidate vendor command/data GATT services (time-sync payload still pending).
        val VERIFIED_GATT_SERVICES: List<UUID> = listOf(
            UUID.fromString("000055ff-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("000056ff-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("000060ff-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("000061ff-0000-1000-8000-00805f9b34fb"),
        )
    }
}

class FitCloudDom3Driver : WatchDriver {
    override val id: String = "swiss_military_dom3"
    override val displayName: String = "Swiss Military DOM 3"
    override val confidence: DriverConfidence = DriverConfidence.PENDING
    override val serviceUuids: List<UUID> = emptyList()

    /**
     * Match ONLY on device name. Do NOT match solely on generic Nordic UART (6e400001-...)
     * so unrelated BLE UART devices are never misidentified as DOM 3.
     */
    override fun matchScore(name: String?, advertisedUuids: List<UUID>): Int {
        val upperName = name?.uppercase(Locale.ROOT).orEmpty()
        return if (
            upperName.contains("DOM 3") ||
            upperName.contains("DOM3") ||
            upperName.contains("SMDOM3")
        ) {
            80
        } else {
            0
        }
    }

    override fun encodeTimePayload(now: ZonedDateTime): ByteArray {
        throw UnsupportedOperationException("Protocol pending capture")
    }

    override fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand> {
        throw UnsupportedOperationException("Protocol pending capture")
    }

    companion object {
        // Verified GATT services observed via inspector (time-sync payload still pending).
        val VERIFIED_GATT_SERVICES: List<UUID> = listOf(
            UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"), // Nordic UART (primary candidate)
            UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb"), // Secondary vendor channel
        )
    }
}
