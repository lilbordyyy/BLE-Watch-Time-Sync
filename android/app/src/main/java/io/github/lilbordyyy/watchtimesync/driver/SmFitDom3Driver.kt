package io.github.lilbordyyy.watchtimesync.driver

import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID

/**
 * Clean-room Swiss Military DOM 3 (SM Fit Pro / SMA BLE v3) time-sync driver.
 * Sends two framed packets over Nordic UART Service:
 * 1) TIME_ZONE (10 bytes)
 * 2) TIME (15 bytes)
 */
class SmFitDom3Driver : WatchDriver {
    override val id: String = "sm_fit_dom3"
    override val displayName: String = "Swiss Military DOM 3 (SM Fit Pro)"
    override val confidence: DriverConfidence = DriverConfidence.INFERRED
    override val serviceUuids: List<UUID> = emptyList()
    override val notifyTargets: List<GattNotifyTarget> = listOf(
        GattNotifyTarget(serviceUuid = NUS_SERVICE_UUID, characteristicUuid = NUS_NOTIFY_CHAR_UUID),
    )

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
        require(now.year in 2000..2255) { "Year must be in 2000..2255, got ${now.year}" }
        val data = byteArrayOf(
            (now.year - 2000).toByte(),
            now.monthValue.toByte(),
            now.dayOfMonth.toByte(),
            now.hour.toByte(),
            now.minute.toByte(),
            now.second.toByte(),
        )
        return buildFrame(CMD_SET, KEY_TIME, FLAG_UPDATE, data)
    }

    fun encodeTimeZonePayload(now: ZonedDateTime): ByteArray {
        val quarterHours = (now.offset.totalSeconds / 900).coerceIn(-128, 127)
        return buildFrame(CMD_SET, KEY_TIME_ZONE, FLAG_UPDATE, byteArrayOf(quarterHours.toByte()))
    }

    override fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand> {
        val tzFrame = encodeTimeZonePayload(now)
        val timeFrame = encodeTimePayload(now)
        return listOf(
            GattWriteCommand(
                serviceUuid = NUS_SERVICE_UUID,
                characteristicUuid = NUS_WRITE_CHAR_UUID,
                payload = tzFrame,
                withResponse = true,
            ),
            GattWriteCommand(
                serviceUuid = NUS_SERVICE_UUID,
                characteristicUuid = NUS_WRITE_CHAR_UUID,
                payload = timeFrame,
                withResponse = true,
            ),
        )
    }

    companion object {
        val NUS_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_WRITE_CHAR_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_NOTIFY_CHAR_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

        private const val MAGIC: Byte = 0xAB.toByte()
        private const val HEADER_VERSION: Byte = 0x01
        private const val CMD_SET: Byte = 0x02
        private const val KEY_TIME: Byte = 0x01
        private const val KEY_TIME_ZONE: Byte = 0x02
        private const val FLAG_UPDATE: Byte = 0x00

        /**
         * CRC-16/ARC (IBM): reflected polynomial 0xA001, init 0x0000, no final XOR.
         */
        fun crc16Arc(data: ByteArray, offset: Int = 0): Int {
            var crc = 0x0000
            for (i in offset until data.size) {
                crc = crc xor (data[i].toInt() and 0xFF)
                repeat(8) {
                    crc = if ((crc and 0x0001) != 0) {
                        (crc ushr 1) xor 0xA001
                    } else {
                        crc ushr 1
                    }
                }
            }
            return crc and 0xFFFF
        }

        private fun buildFrame(cmd: Byte, key: Byte, flag: Byte, data: ByteArray): ByteArray {
            val bodyLen = data.size + 3
            val frame = ByteArray(data.size + 9)
            frame[0] = MAGIC
            frame[1] = HEADER_VERSION
            frame[2] = ((bodyLen shr 8) and 0xFF).toByte()
            frame[3] = (bodyLen and 0xFF).toByte()
            frame[4] = 0x00
            frame[5] = 0x00
            frame[6] = cmd
            frame[7] = key
            frame[8] = flag
            data.copyInto(frame, destinationOffset = 9)
            val crc = crc16Arc(frame, offset = 6)
            frame[4] = ((crc shr 8) and 0xFF).toByte()
            frame[5] = (crc and 0xFF).toByte()
            return frame
        }
    }
}
