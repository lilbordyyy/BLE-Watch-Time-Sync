package io.github.lilbordyyy.watchtimesync.driver

import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID

/**
 * Clean-room Swiss Military DOM 3 (SM Fit Pro / SMA BLE v3) time-sync driver.
 * Requires IDENTITY (first bind) or SESSION (cached mId) handshake before sending:
 * 1) TIME_ZONE (10 bytes)
 * 2) TIME (15 bytes)
 */
class SmFitDom3Driver : WatchDriver {
    override val id: String = "sm_fit_dom3"
    override val displayName: String = "Swiss Military DOM 3 (SM Fit Pro)"
    override val confidence: DriverConfidence = DriverConfidence.VERIFIED
    override val serviceUuids: List<UUID> = emptyList()
    override val notifyTargets: List<GattNotifyTarget> = listOf(
        GattNotifyTarget(serviceUuid = NUS_SERVICE_UUID, characteristicUuid = NUS_NOTIFY_CHAR_UUID),
    )
    override val needsExtendedMtu: Boolean = true
    override val alignToSecondBoundary: Boolean = true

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

    fun buildIdentityCommand(randomId: Int): GattWriteCommand {
        return GattWriteCommand(
            serviceUuid = NUS_SERVICE_UUID,
            characteristicUuid = NUS_WRITE_CHAR_UUID,
            payload = buildFrame(CMD_SESSION, KEY_IDENTITY, FLAG_CREATE, int32Be(randomId)),
            withResponse = true,
        )
    }

    fun buildSessionCommand(sessionId: Int): GattWriteCommand {
        return GattWriteCommand(
            serviceUuid = NUS_SERVICE_UUID,
            characteristicUuid = NUS_WRITE_CHAR_UUID,
            payload = buildFrame(CMD_SESSION, KEY_SESSION, FLAG_CREATE, int32Be(sessionId)),
            withResponse = true,
        )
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

    data class SmaFrame(
        val headerFlags: Int,
        val cmd: Int,
        val key: Int,
        val flag: Int,
        val payload: ByteArray,
        val isNack: Boolean,
        val isReply: Boolean,
    ) {
        fun matchesReply(expectedCmd: Int, expectedKey: Int): Boolean {
            return isReply && ((cmd == -1 && key == -1) || (cmd == expectedCmd && key == expectedKey))
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SmaFrame) return false
            return headerFlags == other.headerFlags &&
                cmd == other.cmd &&
                key == other.key &&
                flag == other.flag &&
                payload.contentEquals(other.payload) &&
                isNack == other.isNack &&
                isReply == other.isReply
        }

        override fun hashCode(): Int {
            var result = headerFlags
            result = 31 * result + cmd
            result = 31 * result + key
            result = 31 * result + flag
            result = 31 * result + payload.contentHashCode()
            result = 31 * result + isNack.hashCode()
            result = 31 * result + isReply.hashCode()
            return result
        }
    }

    companion object {
        val NUS_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_WRITE_CHAR_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_NOTIFY_CHAR_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

        private const val MAGIC: Byte = 0xAB.toByte()
        private const val HEADER_VERSION: Byte = 0x01
        private const val HEADER_FLAG_REPLY = 0x10
        private const val HEADER_FLAG_NACK = 0x20

        const val CMD_SET_INT = 0x02
        const val KEY_TIME_INT = 0x01
        const val KEY_TIME_ZONE_INT = 0x02
        const val CMD_SESSION_INT = 0x03
        const val KEY_IDENTITY_INT = 0x01
        const val KEY_SESSION_INT = 0x02

        private const val CMD_SET: Byte = CMD_SET_INT.toByte()
        private const val KEY_TIME: Byte = KEY_TIME_INT.toByte()
        private const val KEY_TIME_ZONE: Byte = KEY_TIME_ZONE_INT.toByte()
        private const val FLAG_UPDATE: Byte = 0x00

        private const val CMD_SESSION: Byte = CMD_SESSION_INT.toByte()
        private const val KEY_IDENTITY: Byte = KEY_IDENTITY_INT.toByte()
        private const val KEY_SESSION: Byte = KEY_SESSION_INT.toByte()
        private const val FLAG_CREATE: Byte = 0x20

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

        fun parseNotificationFrame(bytes: ByteArray): SmaFrame? {
            if (bytes.size < 6 || bytes[0] != MAGIC) return null
            val headerFlags = bytes[1].toInt() and 0xFF
            val isReply = (headerFlags and HEADER_FLAG_REPLY) != 0
            val isNack = (headerFlags and HEADER_FLAG_NACK) != 0
            val bodyLen = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)

            if (bodyLen == 0) {
                return SmaFrame(
                    headerFlags = headerFlags,
                    cmd = -1,
                    key = -1,
                    flag = -1,
                    payload = ByteArray(0),
                    isNack = isNack,
                    isReply = isReply,
                )
            }

            if (bodyLen < 3 || bytes.size < 6 + bodyLen) {
                return null
            }

            val cmd = bytes[6].toInt() and 0xFF
            val key = bytes[7].toInt() and 0xFF
            val flag = bytes[8].toInt() and 0xFF
            val dataLen = (bodyLen - 3).coerceAtLeast(0)
            val payload = bytes.copyOfRange(9, 9 + dataLen)
            return SmaFrame(
                headerFlags = headerFlags,
                cmd = cmd,
                key = key,
                flag = flag,
                payload = payload,
                isNack = isNack,
                isReply = isReply,
            )
        }

        fun extractSessionId(reply: SmaFrame?, fallbackId: Int): Int {
            if (reply == null || reply.isNack || reply.payload.size < 4) {
                return fallbackId
            }
            val p = reply.payload
            val extracted = ((p[0].toInt() and 0xFF) shl 24) or
                ((p[1].toInt() and 0xFF) shl 16) or
                ((p[2].toInt() and 0xFF) shl 8) or
                (p[3].toInt() and 0xFF)
            return if (extracted != 0) extracted else fallbackId
        }

        private fun int32Be(value: Int): ByteArray = byteArrayOf(
            ((value shr 24) and 0xFF).toByte(),
            ((value shr 16) and 0xFF).toByte(),
            ((value shr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
        )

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
