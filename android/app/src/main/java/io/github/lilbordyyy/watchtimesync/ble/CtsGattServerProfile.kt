package io.github.lilbordyyy.watchtimesync.ble

import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.zone.ZoneRulesException
import java.util.UUID

data class CtsLocalTimeInfo(
    val standardUtcOffset: Byte,
    val daylightSavingOffset: Byte,
) {
    fun encode(): ByteArray = byteArrayOf(standardUtcOffset, daylightSavingOffset)

    companion object {
        const val UNKNOWN_STANDARD_OFFSET: Byte = 0x80.toByte()
        const val UNKNOWN_DAYLIGHT_OFFSET: Byte = 0xFF.toByte()

        fun from(now: ZonedDateTime?): CtsLocalTimeInfo =
            from(now?.zone, now?.toInstant())

        fun from(zone: ZoneId?, instant: Instant?): CtsLocalTimeInfo {
            if (zone == null || instant == null) return UNKNOWN
            return try {
                val rules = zone.rules
                val standardSeconds = rules.getStandardOffset(instant).totalSeconds
                val daylightSeconds = rules.getDaylightSavings(instant).seconds.toInt()
                fromOffsets(standardSeconds, daylightSeconds)
            } catch (_: ZoneRulesException) {
                UNKNOWN
            }
        }

        fun fromOffsets(standardOffsetSeconds: Int?, dstOffsetSeconds: Int?): CtsLocalTimeInfo {
            if (standardOffsetSeconds == null || standardOffsetSeconds % SECONDS_PER_QUARTER_HOUR != 0) {
                return UNKNOWN
            }
            val standardUnits = standardOffsetSeconds / SECONDS_PER_QUARTER_HOUR
            if (standardUnits !in MIN_STANDARD_OFFSET..MAX_STANDARD_OFFSET) {
                return UNKNOWN
            }
            val daylightOffset = when (dstOffsetSeconds) {
                0 -> DST_OFFSET_STANDARD
                1_800 -> DST_OFFSET_HALF_HOUR
                3_600 -> DST_OFFSET_ONE_HOUR
                7_200 -> DST_OFFSET_TWO_HOURS
                else -> UNKNOWN_DAYLIGHT_OFFSET
            }
            return CtsLocalTimeInfo(standardUnits.toByte(), daylightOffset)
        }

        const val DST_OFFSET_STANDARD: Byte = 0x00
        const val DST_OFFSET_HALF_HOUR: Byte = 0x02
        const val DST_OFFSET_ONE_HOUR: Byte = 0x04
        const val DST_OFFSET_TWO_HOURS: Byte = 0x08

        val UNKNOWN = CtsLocalTimeInfo(UNKNOWN_STANDARD_OFFSET, UNKNOWN_DAYLIGHT_OFFSET)

        private const val SECONDS_PER_QUARTER_HOUR = 15 * 60
        private const val MIN_STANDARD_OFFSET = -48
        private const val MAX_STANDARD_OFFSET = 56
    }
}

data class CtsServerStatus(
    val isRunning: Boolean = false,
    val isAdvertising: Boolean = false,
    val connectedDeviceCount: Int = 0,
    val subscribedDeviceCount: Int = 0,
    val lastServedIso: String? = null,
    val statusMessage: String = "Stopped",
)

class CtsGattServerProfile(
    private val adjustReason: Byte = StandardCtsDriver.ADJUST_REASON_NONE,
) {
    private val lock = Any()
    private val connectedPeers = mutableSetOf<Any>()
    private val subscribedPeers = mutableSetOf<Any>()
    private val _status = MutableStateFlow(CtsServerStatus())
    val status: StateFlow<CtsServerStatus> = _status.asStateFlow()

    fun encodeCurrentTime(now: ZonedDateTime): ByteArray =
        StandardCtsDriver.encodeTimePayload(now, adjustReason)

    fun encodeLocalTimeInfo(now: ZonedDateTime?): ByteArray = CtsLocalTimeInfo.from(now).encode()

    fun readCurrentTime(now: ZonedDateTime, offset: Int = 0): ByteArray? =
        slice(encodeCurrentTime(now), offset)

    fun readLocalTimeInfo(now: ZonedDateTime?, offset: Int = 0): ByteArray? =
        slice(encodeLocalTimeInfo(now), offset)

    fun readCccd(peer: Any, offset: Int = 0): ByteArray? {
        val value = synchronized(lock) {
            if (peer in subscribedPeers) CCCD_NOTIFY_VALUE else CCCD_DISABLED_VALUE
        }
        return slice(value, offset)
    }

    fun writeCccd(peer: Any, offset: Int, value: ByteArray): Boolean {
        if (offset != 0 || value.size != 2) return false
        val configuration = (value[0].toInt() and 0xFF) or ((value[1].toInt() and 0xFF) shl 8)
        if (configuration != 0 && configuration != 1) return false
        synchronized(lock) {
            if (configuration == 1) {
                connectedPeers.add(peer)
                subscribedPeers.add(peer)
            } else {
                subscribedPeers.remove(peer)
            }
            updateCountsLocked()
        }
        return true
    }

    fun setConnected(peer: Any, connected: Boolean) {
        synchronized(lock) {
            if (connected) {
                connectedPeers.add(peer)
            } else {
                connectedPeers.remove(peer)
                subscribedPeers.remove(peer)
            }
            updateCountsLocked()
        }
    }

    fun subscribedPeers(): List<Any> = synchronized(lock) { subscribedPeers.toList() }

    fun markServed(now: ZonedDateTime) {
        synchronized(lock) {
            _status.value = _status.value.copy(lastServedIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        }
    }

    fun updateServerState(
        running: Boolean,
        advertising: Boolean = false,
        message: String,
    ) {
        synchronized(lock) {
            _status.value = _status.value.copy(
                isRunning = running,
                isAdvertising = advertising,
                statusMessage = message,
            )
        }
    }

    fun setAdvertising(advertising: Boolean, message: String) {
        synchronized(lock) {
            _status.value = _status.value.copy(
                isAdvertising = advertising,
                statusMessage = message,
            )
        }
    }

    fun reset() {
        synchronized(lock) {
            connectedPeers.clear()
            subscribedPeers.clear()
            _status.value = CtsServerStatus()
        }
    }

    private fun updateCountsLocked() {
        _status.value = _status.value.copy(
            connectedDeviceCount = connectedPeers.size,
            subscribedDeviceCount = subscribedPeers.size,
        )
    }

    private fun slice(value: ByteArray, offset: Int): ByteArray? {
        if (offset < 0 || offset > value.size) return null
        return value.copyOfRange(offset, value.size)
    }

    companion object {
        val CURRENT_TIME_CHAR_UUID: UUID = StandardCtsDriver.CHAR_UUID
        val LOCAL_TIME_INFO_CHAR_UUID: UUID = StandardCtsDriver.LOCAL_TIME_INFO_CHAR_UUID
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val CCCD_DISABLED_VALUE = byteArrayOf(0x00, 0x00)
        private val CCCD_NOTIFY_VALUE = byteArrayOf(0x01, 0x00)
    }
}

internal interface CtsGattServerTransport {
    fun notify(peer: Any, value: ByteArray): Boolean
    fun clear()
}

internal class CtsGattServerCoordinator(
    private val profile: CtsGattServerProfile,
    private val transport: CtsGattServerTransport,
    private val nowProvider: () -> ZonedDateTime = { ZonedDateTime.now() },
) {
    fun onConnected(peer: Any) = profile.setConnected(peer, true)

    fun onDisconnected(peer: Any) = profile.setConnected(peer, false)

    fun read(characteristic: UUID, offset: Int): ByteArray? {
        val now = nowProvider()
        val value = when (characteristic) {
            CtsGattServerProfile.CURRENT_TIME_CHAR_UUID -> profile.readCurrentTime(now, offset)
            CtsGattServerProfile.LOCAL_TIME_INFO_CHAR_UUID -> profile.readLocalTimeInfo(now, offset)
            else -> null
        }
        if (value != null) profile.markServed(now)
        return value
    }

    fun readCccd(peer: Any, offset: Int): ByteArray? = profile.readCccd(peer, offset)

    fun writeCccd(peer: Any, offset: Int, value: ByteArray): Boolean =
        profile.writeCccd(peer, offset, value)

    fun pushTimeNotification(): Int {
        if (!profile.status.value.isRunning) return 0
        val peers = profile.subscribedPeers()
        if (peers.isEmpty()) return 0
        val now = nowProvider()
        val payload = StandardCtsDriver.encodeTimePayload(now, StandardCtsDriver.ADJUST_REASON_MANUAL)
        var sent = 0
        peers.forEach { peer ->
            if (transport.notify(peer, payload.copyOf())) sent++
        }
        if (sent > 0) profile.markServed(now)
        return sent
    }

    fun shutdown() {
        try {
            transport.clear()
        } finally {
            profile.reset()
        }
    }
}

internal interface CtsServerController {
    val status: StateFlow<CtsServerStatus>
    fun start(advertise: Boolean)
    fun stop()
    fun pushTimeNotification()
    fun onPermissionDenied()
}
