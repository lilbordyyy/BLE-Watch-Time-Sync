package io.github.lilbordyyy.watchtimesync.driver

import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID

class KospetT2Driver : WatchDriver {
    override val id: String = "kospet_tank_t2"
    override val displayName: String = "Kospet Tank T2"
    override val confidence: DriverConfidence = DriverConfidence.PENDING
    override val serviceUuids: List<UUID> = listOf(SERVICE_UUID)

    override fun matchScore(name: String?, advertisedUuids: List<UUID>): Int {
        var score = 0
        val upperName = name?.uppercase(Locale.ROOT).orEmpty()
        if (upperName.contains("TANK T2") || upperName.contains("TANK_T2")) {
            score += 80
        }
        if (advertisedUuids.any { it == SERVICE_UUID || it.toString().lowercase(Locale.ROOT).contains("5536") }) {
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
    }
}

class FitCloudDom3Driver : WatchDriver {
    override val id: String = "swiss_military_dom3"
    override val displayName: String = "Swiss Military DOM 3"
    override val confidence: DriverConfidence = DriverConfidence.PENDING
    override val serviceUuids: List<UUID> = emptyList()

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
}
