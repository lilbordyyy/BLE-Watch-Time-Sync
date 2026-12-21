package io.github.lilbordyyy.watchtimesync.driver

import java.time.ZonedDateTime
import java.util.UUID

enum class DriverConfidence(val label: String) {
    VERIFIED("verified"),
    PUBLIC_SPEC("public spec"),
    INFERRED("inferred"),
    PENDING("pending"),
}

data class GattWriteCommand(
    val serviceUuid: UUID,
    val characteristicUuid: UUID,
    val payload: ByteArray,
    val withResponse: Boolean = true,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GattWriteCommand) return false
        return serviceUuid == other.serviceUuid &&
            characteristicUuid == other.characteristicUuid &&
            payload.contentEquals(other.payload) &&
            withResponse == other.withResponse
    }

    override fun hashCode(): Int {
        var result = serviceUuid.hashCode()
        result = 31 * result + characteristicUuid.hashCode()
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + withResponse.hashCode()
        return result
    }
}

interface WatchDriver {
    val id: String
    val displayName: String
    val confidence: DriverConfidence
    val serviceUuids: List<UUID>

    fun matchScore(name: String?, advertisedUuids: List<UUID>): Int

    fun encodeTimePayload(now: ZonedDateTime): ByteArray

    fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand>

    fun canWriteSafely(): Boolean =
        confidence == DriverConfidence.VERIFIED || confidence == DriverConfidence.PUBLIC_SPEC
}
