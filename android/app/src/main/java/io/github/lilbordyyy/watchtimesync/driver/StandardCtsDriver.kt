package io.github.lilbordyyy.watchtimesync.driver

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
    override fun encodeTimePayload(now: ZonedDateTime): ByteArray {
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
            ADJUST_REASON_MANUAL,
        )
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

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
        val CHAR_UUID: UUID = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")
        private const val ADJUST_REASON_MANUAL: Byte = 0x01
    }
}
