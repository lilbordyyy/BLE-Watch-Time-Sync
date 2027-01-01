package io.github.lilbordyyy.watchtimesync.driver

import io.github.lilbordyyy.watchtimesync.ble.CtsLocalTimeInfo
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.util.UUID

class StandardCtsDriver : WatchDriver {
    override val id: String = "cts"
    override val displayName: String = "Standard BLE CTS"
    override val confidence: DriverConfidence = DriverConfidence.PUBLIC_SPEC
    override val serviceUuids: List<UUID> = listOf(SERVICE_UUID)

    override fun matchScore(name: String?, advertisedUuids: List<UUID>): Int {
        return if (advertisedUuids.any { it == SERVICE_UUID }) 100 else 0
    }

    /**
     * Exact 10-byte Bluetooth SIG Current Time format matching
     * poc-python/src/ble_watch_timesync/drivers/standard_cts.py.
     */
    override fun encodeTimePayload(now: ZonedDateTime): ByteArray =
        encodeTimePayload(now, ADJUST_REASON_MANUAL)

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
        val CHAR_UUID: UUID = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")
        val LOCAL_TIME_INFO_CHAR_UUID: UUID = UUID.fromString("00002a0f-0000-1000-8000-00805f9b34fb")
        val REFERENCE_TIME_INFO_CHAR_UUID: UUID = UUID.fromString("00002a14-0000-1000-8000-00805f9b34fb")

        const val ADJUST_REASON_NONE: Byte = 0x00
        const val ADJUST_REASON_MANUAL: Byte = 0x01
        const val ADJUST_REASON_EXTERNAL_REFERENCE: Byte = 0x02
        const val ADJUST_REASON_TIME_ZONE_CHANGE: Byte = 0x04
        const val ADJUST_REASON_DST_CHANGE: Byte = 0x08

        fun decodeTimePayload(payload: ByteArray): LocalDateTime {
            require(payload.size == 10) { "CTS Current Time payload must be 10 bytes, got ${payload.size}" }
            val year = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
            require(year in 1582..9999) { "CTS year must be in 1582..9999, got $year" }
            return LocalDateTime.of(
                year,
                payload[2].toInt() and 0xFF,
                payload[3].toInt() and 0xFF,
                payload[4].toInt() and 0xFF,
                payload[5].toInt() and 0xFF,
                payload[6].toInt() and 0xFF,
                (((payload[8].toInt() and 0xFF) * 1_000_000_000L) / 256L).toInt(),
            )
        }

        fun calculateDriftSeconds(payload: ByteArray, now: ZonedDateTime): Double {
            val delta = Duration.between(now.toLocalDateTime(), decodeTimePayload(payload))
            return delta.seconds + delta.nano / 1_000_000_000.0
        }

        fun encodeLocalTimeInfo(now: ZonedDateTime): ByteArray =
            CtsLocalTimeInfo.from(now).encode()

        fun encodeTimePayload(
            now: ZonedDateTime,
            adjustReason: Byte = ADJUST_REASON_MANUAL,
        ): ByteArray {
            val year = now.year
            require(year in 0..0xFFFF) { "Year must be in 0..65535, got $year" }
            val microseconds = now.nano / 1_000
            val fractions256 = ((microseconds.toLong() * 256L) / 1_000_000L).toInt().coerceIn(0, 255)
            return byteArrayOf(
                (year and 0xFF).toByte(),
                ((year shr 8) and 0xFF).toByte(),
                now.monthValue.toByte(),
                now.dayOfMonth.toByte(),
                now.hour.toByte(),
                now.minute.toByte(),
                now.second.toByte(),
                now.dayOfWeek.value.toByte(), // ISO: 1 = Mon .. 7 = Sun
                fractions256.toByte(),
                adjustReason,
            )
        }
    }

    override fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand> {
        return listOf(
            GattWriteCommand(
                serviceUuid = SERVICE_UUID,
                characteristicUuid = CHAR_UUID,
                payload = encodeTimePayload(now),
                withResponse = true,
            ),
        )
    }
}
