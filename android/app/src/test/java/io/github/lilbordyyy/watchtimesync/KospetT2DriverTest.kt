package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.driver.DriverConfidence
import io.github.lilbordyyy.watchtimesync.driver.KospetT2Driver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

class KospetT2DriverTest {
    private val driver = KospetT2Driver()

    private fun ByteArray.toHexUpper(): String = joinToString("") { "%02X".format(it) }

    @Test
    fun encodesExpectedEightByteTimeCommand() {
        val dt = ZonedDateTime.of(2026, 12, 21, 21, 30, 45, 0, ZoneOffset.ofHours(6))
        val commands = driver.buildSyncCommands(dt)

        assertEquals(1, commands.size)
        val cmd = commands.first()
        assertEquals(KospetT2Driver.TIME_SERVICE_UUID, cmd.serviceUuid)
        assertEquals(KospetT2Driver.TIME_WRITE_CHAR_UUID, cmd.characteristicUuid)
        assertTrue(cmd.withResponse)
        assertEquals(8, cmd.payload.size)
        assertEquals("A307EA0C15151E2D", cmd.payload.toHexUpper())
    }

    @Test
    fun driverMetadataAndNotifyTargetMatchSpec() {
        assertEquals(DriverConfidence.VERIFIED, driver.confidence)
        assertTrue(driver.canWriteSafely())
        assertEquals(false, driver.needsExtendedMtu)
        assertEquals(1, driver.notifyTargets.size)
        assertEquals(
            UUID.fromString("000055ff-0000-1000-8000-00805f9b34fb"),
            driver.notifyTargets.first().serviceUuid,
        )
        assertEquals(
            UUID.fromString("000033f2-0000-1000-8000-00805f9b34fb"),
            driver.notifyTargets.first().characteristicUuid,
        )
    }

    @Test
    fun batteryOnlyAdvertisementDoesNotMatch() {
        val batteryService = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        assertEquals(0, driver.matchScore("Random Battery Device", listOf(batteryService)))
    }

    @Test
    fun unrelatedUuidContaining5536DoesNotMatch() {
        val unrelated = UUID.fromString("12345678-5536-4000-8000-000000000000")
        assertEquals(0, driver.matchScore("Random Sensor", listOf(unrelated)))
    }

    @Test
    fun rejectsOutOfRangeYears() {
        val negativeYear = ZonedDateTime.of(-1, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
        val tooLate = ZonedDateTime.of(65536, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
        assertTrue(runCatching { driver.encodeTimePayload(negativeYear) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { driver.encodeTimePayload(tooLate) }.exceptionOrNull() is IllegalArgumentException)
    }
}
