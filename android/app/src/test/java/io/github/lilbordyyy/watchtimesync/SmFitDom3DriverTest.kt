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
        assertEquals(DriverConfidence.VERIFIED, driver.confidence)
        assertTrue(driver.canWriteSafely())
        assertTrue(driver.needsExtendedMtu)
        assertEquals(
            UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
            driver.notifyTargets.first().characteristicUuid,
        )

        val nordicUart = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        assertEquals(0, driver.matchScore("Random UART Sensor", listOf(nordicUart)))
        assertEquals("sm_fit_dom3", DriverRegistry.findById("fitcloud_dom3")?.id)
        assertEquals("sm_fit_dom3", DriverRegistry.findById("swiss_military_dom3")?.id)
    }

    @Test
    fun buildsIdentityAndSessionFramesWithValidCrcs() {
        val identity = driver.buildIdentityCommand(0x12345678).payload
        assertEquals(13, identity.size)
        assertEquals(0xAB.toByte(), identity[0])
        assertEquals(0x01.toByte(), identity[1])
        assertEquals(7, readUint16Be(identity, 2))
        assertEquals(SmFitDom3Driver.crc16Arc(identity, 6), readUint16Be(identity, 4))
        assertEquals(0x03.toByte(), identity[6])
        assertEquals(0x01.toByte(), identity[7])
        assertEquals(0x20.toByte(), identity[8])
        assertEquals(0x12.toByte(), identity[9])
        assertEquals(0x78.toByte(), identity[12])

        val session = driver.buildSessionCommand(0x01020304).payload
        assertEquals(13, session.size)
        assertEquals(0xAB.toByte(), session[0])
        assertEquals(0x01.toByte(), session[1])
        assertEquals(7, readUint16Be(session, 2))
        assertEquals(SmFitDom3Driver.crc16Arc(session, 6), readUint16Be(session, 4))
        assertEquals(0x03.toByte(), session[6])
        assertEquals(0x02.toByte(), session[7])
        assertEquals(0x20.toByte(), session[8])
        assertEquals(0x01.toByte(), session[9])
        assertEquals(0x04.toByte(), session[12])
    }

    @Test
    fun parsesNotificationFrameAndDetectsNackAndSessionId() {
        val nack = byteArrayOf(0xAB.toByte(), 0x31, 0x00, 0x03, 0x00, 0x00, 0x03, 0x02, 0x20)
        val parsedNack = SmFitDom3Driver.parseNotificationFrame(nack)
        assertTrue(parsedNack != null && parsedNack.isNack && parsedNack.isReply)
        assertEquals(99, SmFitDom3Driver.extractSessionId(parsedNack, fallbackId = 99))

        val ack = byteArrayOf(
            0xAB.toByte(), 0x11, 0x00, 0x07, 0x00, 0x00, 0x03, 0x01, 0x20,
            0x00, 0x01, 0x02, 0x03,
        )
        val parsedAck = SmFitDom3Driver.parseNotificationFrame(ack)
        assertTrue(parsedAck != null && !parsedAck.isNack && parsedAck.isReply)
        assertEquals(0x00010203, SmFitDom3Driver.extractSessionId(parsedAck, fallbackId = 99))
    }

    @Test
    fun parsesHeaderOnlyAckNackAndRejectsTruncatedFrames() {
        val headerOnlyAck = byteArrayOf(0xAB.toByte(), 0x11, 0x00, 0x00, 0x00, 0x00)
        val parsedAck = SmFitDom3Driver.parseNotificationFrame(headerOnlyAck)
        assertTrue(parsedAck != null && parsedAck.isReply && !parsedAck.isNack)
        assertEquals(-1, parsedAck!!.cmd)
        assertEquals(-1, parsedAck.key)
        assertEquals(0, parsedAck.payload.size)
        assertTrue(parsedAck.matchesReply(SmFitDom3Driver.CMD_SET_INT, SmFitDom3Driver.KEY_TIME_INT))

        val headerOnlyNack = byteArrayOf(0xAB.toByte(), 0x31, 0x00, 0x00, 0x00, 0x00)
        val parsedNack = SmFitDom3Driver.parseNotificationFrame(headerOnlyNack)
        assertTrue(parsedNack != null && parsedNack.isReply && parsedNack.isNack)

        // bodyLen = 7 claims 13 total bytes, only 9 present -> truncated -> null
        val truncated = byteArrayOf(0xAB.toByte(), 0x11, 0x00, 0x07, 0x00, 0x00, 0x03, 0x01, 0x20)
        assertEquals(null, SmFitDom3Driver.parseNotificationFrame(truncated))
    }

    @Test
    fun matchesReplyIgnoresUnsolicitedNonReplyFrames() {
        val unsolicited = byteArrayOf(0xAB.toByte(), 0x01, 0x00, 0x03, 0x00, 0x00, 0x02, 0x01, 0x00)
        val parsed = SmFitDom3Driver.parseNotificationFrame(unsolicited)
        assertTrue(parsed != null && !parsed.isReply)
        assertTrue(!parsed!!.matchesReply(SmFitDom3Driver.CMD_SET_INT, SmFitDom3Driver.KEY_TIME_INT))
    }

    @Test
    fun rejectsOutOfRangeYears() {
        val tooEarly = ZonedDateTime.of(1999, 12, 31, 23, 59, 59, 0, ZoneOffset.UTC)
        val tooLate = ZonedDateTime.of(2256, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
        assertTrue(runCatching { driver.encodeTimePayload(tooEarly) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { driver.encodeTimePayload(tooLate) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun parseNotificationFrameRejectsShortNonZeroBodyLen() {
        val bodyLenOne = byteArrayOf(0xAB.toByte(), 0x11, 0x00, 0x01, 0x00, 0x00, 0x03, 0x01, 0x20)
        val bodyLenTwo = byteArrayOf(0xAB.toByte(), 0x11, 0x00, 0x02, 0x00, 0x00, 0x03, 0x01, 0x20)
        assertEquals(null, SmFitDom3Driver.parseNotificationFrame(bodyLenOne))
        assertEquals(null, SmFitDom3Driver.parseNotificationFrame(bodyLenTwo))
    }
}
