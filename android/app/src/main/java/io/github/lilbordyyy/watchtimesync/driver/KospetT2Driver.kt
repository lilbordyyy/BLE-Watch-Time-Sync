package io.github.lilbordyyy.watchtimesync.driver

import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID

/**
 * Clean-room Kospet Tank T2 time-sync driver (8-byte 0xA3 command, no checksum).
 * Extracted from companion app protocol spec; confidence remains INFERRED until
 * confirmed on physical hardware.
 */
class KospetT2Driver : WatchDriver {
    override val id: String = "kospet_tank_t2"
    override val displayName: String = "Kospet Tank T2"
    override val confidence: DriverConfidence = DriverConfidence.INFERRED
    override val serviceUuids: List<UUID> = listOf(ADVERTISED_SERVICE_UUID)
    override val notifyTargets: List<GattNotifyTarget> = listOf(
        GattNotifyTarget(serviceUuid = TIME_SERVICE_UUID, characteristicUuid = TIME_NOTIFY_CHAR_UUID),
    )

    override fun matchScore(name: String?, advertisedUuids: List<UUID>): Int {
        var score = 0
        val upperName = name?.uppercase(Locale.ROOT).orEmpty()
        if (upperName.contains("TANK T2") || upperName.contains("TANK_T2")) {
            score += 80
        }
        if (
            advertisedUuids.any {
                it == ADVERTISED_SERVICE_UUID || it.toString().lowercase(Locale.ROOT).contains("5536")
            }
        ) {
            score += 40
        }
        return score
    }

    override fun encodeTimePayload(now: ZonedDateTime): ByteArray {
        val year = now.year
        return byteArrayOf(
            CMD_SET_TIME,
            ((year shr 8) and 0xFF).toByte(),
            (year and 0xFF).toByte(),
            now.monthValue.toByte(),
            now.dayOfMonth.toByte(),
            now.hour.toByte(),
            now.minute.toByte(),
            now.second.toByte(),
        )
    }

    override fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand> {
        return listOf(
            GattWriteCommand(
                serviceUuid = TIME_SERVICE_UUID,
                characteristicUuid = TIME_WRITE_CHAR_UUID,
                payload = encodeTimePayload(now),
                withResponse = true,
            ),
        )
    }

    companion object {
        val ADVERTISED_SERVICE_UUID: UUID = UUID.fromString("00005536-0000-1000-8000-00805f9b34fb")
        val TIME_SERVICE_UUID: UUID = UUID.fromString("000055ff-0000-1000-8000-00805f9b34fb")
        val TIME_WRITE_CHAR_UUID: UUID = UUID.fromString("000033f1-0000-1000-8000-00805f9b34fb")
        val TIME_NOTIFY_CHAR_UUID: UUID = UUID.fromString("000033f2-0000-1000-8000-00805f9b34fb")
        private const val CMD_SET_TIME: Byte = 0xA3.toByte()
    }
}
