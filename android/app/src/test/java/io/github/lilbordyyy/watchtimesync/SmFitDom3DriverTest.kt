package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.driver.DriverConfidence
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.SmFitDom3Driver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

class SmFitDom3DriverTest {
    private val driver = SmFitDom3Driver()

    private fun readUint16Be(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }

    @Test
    fun crc16ArcMatchesKnownCheckVector() {
        assertEquals(0xBB3D, SmFitDom3Driver.crc16Arc("123456789".toByteArray()))
    }

    @Test
    fun buildsTimeZoneThenTimeFramesWithValidCrcs() {
        val dt = ZonedDateTime.of(2026, 12, 21, 21, 30, 45, 0, ZoneOffset.ofHours(6))
        val commands = driver.buildSyncCommands(dt)

        assertEquals(2, commands.size)
        val tzCmd = commands[0]
        val timeCmd = commands[1]

        assertEquals(SmFitDom3Driver.NUS_SERVICE_UUID, tzCmd.serviceUuid)
        assertEquals(SmFitDom3Driver.NUS_WRITE_CHAR_UUID, tzCmd.characteristicUuid)
        assertTrue(tzCmd.withResponse)
        assertTrue(timeCmd.withResponse)

        // Packet 1: TIME_ZONE (10 bytes)
        val tz = tzCmd.payload
        assertEquals(10, tz.size)
        assertEquals(0xAB.toByte(), tz[0])
        assertEquals(0x01.toByte(), tz[1])
        assertEquals(4, readUint16Be(tz, 2))
        assertEquals(SmFitDom3Driver.crc16Arc(tz, 6), readUint16Be(tz, 4))
        assertEquals(0x02.toByte(), tz[6])
        assertEquals(0x02.toByte(), tz[7])
        assertEquals(0x00.toByte(), tz[8])
        assertEquals(0x18.toByte(), tz[9]) // UTC+6 = 24 quarter-hours

        // Packet 2: TIME (15 bytes)
        val tm = timeCmd.payload
        assertEquals(15, tm.size)
        assertEquals(0xAB.toByte(), tm[0])
        assertEquals(0x01.toByte(), tm[1])
        assertEquals(9, readUint16Be(tm, 2))
        assertEquals(SmFitDom3Driver.crc16Arc(tm, 6), readUint16Be(tm, 4))
        assertEquals(0x02.toByte(), tm[6])
        assertEquals(0x01.toByte(), tm[7])
        assertEquals(0x00.toByte(), tm[8])
        assertEquals(26.toByte(), tm[9])
        assertEquals(12.toByte(), tm[10])
        assertEquals(21.toByte(), tm[11])
        assertEquals(21.toByte(), tm[12])
        assertEquals(30.toByte(), tm[13])
        assertEquals(45.toByte(), tm[14])
    }

    @Test
    fun encodesPositiveZeroAndNegativeUtcOffsets() {
        val plusSix = ZonedDateTime.of(2026, 12, 21, 12, 0, 0, 0, ZoneOffset.ofHours(6))
        val utc = ZonedDateTime.of(2026, 12, 21, 12, 0, 0, 0, ZoneOffset.UTC)
        val minusFive = ZonedDateTime.of(2026, 12, 21, 12, 0, 0, 0, ZoneOffset.ofHours(-5))

        assertEquals(0x18.toByte(), driver.encodeTimeZonePayload(plusSix)[9])
        assertEquals(0x00.toByte(), driver.encodeTimeZonePayload(utc)[9])
        assertEquals(0xEC.toByte(), driver.encodeTimeZonePayload(minusFive)[9])
    }

    @Test
    fun metadataScanMatchingAndLegacyAlias() {
        assertEquals(DriverConfidence.INFERRED, driver.confidence)
        assertTrue(driver.canWriteSafely())
        assertEquals(
            UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
            driver.notifyTargets.first().characteristicUuid,
        )

        val nordicUart = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        assertEquals(0, driver.matchScore("Random UART Sensor", listOf(nordicUart)))
        assertEquals("sm_fit_dom3", DriverRegistry.findById("fitcloud_dom3")?.id)
        assertEquals("sm_fit_dom3", DriverRegistry.findById("swiss_military_dom3")?.id)
    }
}
