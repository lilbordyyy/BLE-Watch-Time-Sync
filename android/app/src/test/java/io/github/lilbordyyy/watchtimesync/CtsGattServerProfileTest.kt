package io.github.lilbordyyy.watchtimesync

import android.bluetooth.BluetoothGatt
import io.github.lilbordyyy.watchtimesync.ble.CtsGattServerCoordinator
import io.github.lilbordyyy.watchtimesync.ble.CtsGattServerManager
import io.github.lilbordyyy.watchtimesync.ble.CtsGattServerProfile
import io.github.lilbordyyy.watchtimesync.ble.CtsGattServerTransport
import io.github.lilbordyyy.watchtimesync.ble.CtsLocalTimeInfo
import io.github.lilbordyyy.watchtimesync.ble.CtsReferenceTimeInfo
import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

class CtsGattServerProfileTest {
    private fun time(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        zone: ZoneId,
    ): ZonedDateTime = ZonedDateTime.of(year, month, day, hour, 0, 0, 0, zone)

    @Test
    fun encodesAllCurrentTimeAdjustReasons() {
        val now = ZonedDateTime.of(2026, 5, 13, 14, 30, 45, 500_000_000, ZoneOffset.UTC)
        assertEquals(0x00.toByte(), StandardCtsDriver.ADJUST_REASON_NONE)
        assertEquals(0x01.toByte(), StandardCtsDriver.ADJUST_REASON_MANUAL)
        assertEquals(0x02.toByte(), StandardCtsDriver.ADJUST_REASON_EXTERNAL_REFERENCE)
        assertEquals(0x04.toByte(), StandardCtsDriver.ADJUST_REASON_TIME_ZONE_CHANGE)
        assertEquals(0x08.toByte(), StandardCtsDriver.ADJUST_REASON_DST_CHANGE)
        val reasons = listOf(
            StandardCtsDriver.ADJUST_REASON_NONE,
            StandardCtsDriver.ADJUST_REASON_MANUAL,
            StandardCtsDriver.ADJUST_REASON_EXTERNAL_REFERENCE,
            StandardCtsDriver.ADJUST_REASON_TIME_ZONE_CHANGE,
            StandardCtsDriver.ADJUST_REASON_DST_CHANGE,
        )
        reasons.forEach { reason ->
            assertEquals(reason, StandardCtsDriver.encodeTimePayload(now, reason).last())
        }
        assertArrayEquals(
            StandardCtsDriver.encodeTimePayload(now),
            StandardCtsDriver.encodeTimePayload(now, StandardCtsDriver.ADJUST_REASON_MANUAL),
        )
        assertEquals(
            StandardCtsDriver.ADJUST_REASON_NONE,
            CtsGattServerProfile().encodeCurrentTime(now).last(),
        )
        assertEquals(
            StandardCtsDriver.ADJUST_REASON_EXTERNAL_REFERENCE,
            CtsGattServerProfile(StandardCtsDriver.ADJUST_REASON_EXTERNAL_REFERENCE)
                .encodeCurrentTime(now)
                .last(),
        )
    }

    @Test
    fun localTimeInfoEncodesUtcQuarterHourAndNegativeOffsets() {
        assertLocalTimeInfo(ZoneOffset.UTC, 0, 0)
        assertLocalTimeInfo(ZoneId.of("Asia/Kolkata"), 22, 0)
        assertLocalTimeInfo(ZoneId.of("Asia/Kathmandu"), 23, 0)
        assertLocalTimeInfo(ZoneOffset.ofHoursMinutes(5, 30), 22, 0)
        assertLocalTimeInfo(ZoneOffset.ofHoursMinutes(5, 45), 23, 0)
        assertLocalTimeInfo(ZoneOffset.ofHoursMinutes(-5, -30), -22, 0)
    }

    @Test
    fun localTimeInfoUsesStandardOffsetAndMapsDaylightSavings() {
        val newYork = ZoneId.of("America/New_York")
        val winter = CtsLocalTimeInfo.from(time(2026, 1, 15, 12, newYork))
        val summer = CtsLocalTimeInfo.from(time(2026, 7, 15, 12, newYork))
        assertEquals(-20, winter.standardUtcOffset.toInt())
        assertEquals(0, winter.daylightSavingOffset.toInt())
        assertEquals(-20, summer.standardUtcOffset.toInt())
        assertEquals(4, summer.daylightSavingOffset.toInt())

        val lordHowe = ZoneId.of("Australia/Lord_Howe")
        val halfHourDst = CtsLocalTimeInfo.from(time(2026, 1, 15, 12, lordHowe))
        val halfHourStd = CtsLocalTimeInfo.from(time(2026, 7, 15, 12, lordHowe))
        assertEquals(42, halfHourDst.standardUtcOffset.toInt())
        assertEquals(2, halfHourDst.daylightSavingOffset.toInt())
        assertEquals(42, halfHourStd.standardUtcOffset.toInt())
        assertEquals(0, halfHourStd.daylightSavingOffset.toInt())

        val doubleDst = CtsLocalTimeInfo.fromOffsets(standardOffsetSeconds = 0, dstOffsetSeconds = 7_200)
        assertEquals(0, doubleDst.standardUtcOffset.toInt())
        assertEquals(8, doubleDst.daylightSavingOffset.toInt())

        val doubleCountingGuard = CtsLocalTimeInfo.from(
            time(2026, 7, 15, 12, ZoneId.of("Europe/Berlin")),
        )
        assertEquals(4, doubleCountingGuard.standardUtcOffset.toInt())
        assertEquals(4, doubleCountingGuard.daylightSavingOffset.toInt())
        assertEquals(8, time(2026, 7, 15, 12, ZoneId.of("Europe/Berlin")).offset.totalSeconds / 900)
    }

    @Test
    fun localTimeInfoReturnsUnknownForInvalidOrMissingZones() {
        val unknown = byteArrayOf(0x80.toByte(), 0xFF.toByte())
        assertArrayEquals(unknown, CtsLocalTimeInfo.from(now = null).encode())
        assertArrayEquals(
            unknown,
            CtsLocalTimeInfo.from(
                ZoneOffset.ofHoursMinutes(0, 10),
                Instant.parse("2026-01-01T00:00:00Z"),
            ).encode(),
        )
        assertArrayEquals(
            unknown,
            CtsLocalTimeInfo.from(
                ZoneOffset.ofHours(15),
                Instant.parse("2026-01-01T00:00:00Z"),
            ).encode(),
        )
        assertArrayEquals(
            unknown,
            CtsLocalTimeInfo.from(
                ZoneOffset.ofHours(-13),
                Instant.parse("2026-01-01T00:00:00Z"),
            ).encode(),
        )
        val unknownDst = CtsLocalTimeInfo.fromOffsets(standardOffsetSeconds = 0, dstOffsetSeconds = 2_700)
        assertArrayEquals(byteArrayOf(0x00, 0xFF.toByte()), unknownDst.encode())
    }

    @Test
    fun cccdTracksSubscribeUnsubscribeInvalidWritesAndDisconnect() {
        val profile = CtsGattServerProfile()
        val peer = Any()
        assertArrayEquals(byteArrayOf(0, 0), profile.readCccd(peer))
        assertFalse(profile.writeCccd(peer, 0, byteArrayOf(1)))
        assertFalse(profile.writeCccd(peer, 1, byteArrayOf(1, 0)))
        assertFalse(profile.writeCccd(peer, 0, byteArrayOf(2, 0)))
        assertEquals(0, profile.status.value.subscribedDeviceCount)

        assertTrue(profile.writeCccd(peer, 0, byteArrayOf(1, 0)))
        assertArrayEquals(byteArrayOf(1, 0), profile.readCccd(peer))
        assertEquals(1, profile.status.value.connectedDeviceCount)
        assertEquals(1, profile.status.value.subscribedDeviceCount)
        assertTrue(profile.writeCccd(peer, 0, byteArrayOf(0, 0)))
        assertEquals(1, profile.status.value.connectedDeviceCount)
        assertEquals(0, profile.status.value.subscribedDeviceCount)
        assertTrue(profile.writeCccd(peer, 0, byteArrayOf(1, 0)))
        profile.setConnected(peer, true)
        assertEquals(1, profile.status.value.connectedDeviceCount)
        profile.setConnected(peer, false)
        assertEquals(0, profile.status.value.connectedDeviceCount)
        assertEquals(0, profile.status.value.subscribedDeviceCount)
    }

    @Test
    fun readsSlicePayloadAndRejectInvalidOffsets() {
        val now = ZonedDateTime.of(2026, 5, 13, 14, 30, 45, 500_000_000, ZoneOffset.UTC)
        val profile = CtsGattServerProfile()
        val currentTime = profile.readCurrentTime(now)!!
        assertEquals(10, currentTime.size)
        assertArrayEquals(currentTime.copyOfRange(4, 10), profile.readCurrentTime(now, 4))
        assertArrayEquals(byteArrayOf(), profile.readCurrentTime(now, 10))
        assertNull(profile.readCurrentTime(now, 11))
        assertNull(profile.readCurrentTime(now, -1))

        val localInfo = profile.readLocalTimeInfo(now)!!
        assertEquals(2, localInfo.size)
        assertArrayEquals(byteArrayOf(localInfo[1]), profile.readLocalTimeInfo(now, 1))
        assertNull(profile.readLocalTimeInfo(now, 3))
    }

    @Test
    fun exposesOptionalReferenceTimeInfoWithBluetoothSigFourByteFormatAndOffsets() {
        val info = CtsReferenceTimeInfo(
            timeSource = CtsReferenceTimeInfo.TIME_SOURCE_MANUAL,
            timeAccuracy = 8,
            daysSinceUpdate = 3,
            hoursSinceUpdate = 14,
        )
        assertArrayEquals(byteArrayOf(0x04, 0x08, 0x03, 0x0E), info.encode())
        val unknownDays = CtsReferenceTimeInfo(
            timeSource = CtsReferenceTimeInfo.TIME_SOURCE_UNKNOWN,
            timeAccuracy = CtsReferenceTimeInfo.ACCURACY_UNKNOWN,
            daysSinceUpdate = CtsReferenceTimeInfo.UNKNOWN_DAYS,
            hoursSinceUpdate = 5,
        )
        assertArrayEquals(
            byteArrayOf(0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            unknownDays.encode(),
        )
        val profile = CtsGattServerProfile(referenceTimeInfo = info)
        assertNull(profile.readReferenceTimeInfo())
        profile.setReferenceTimeInfoEnabled(true)
        assertArrayEquals(info.encode(), profile.readReferenceTimeInfo())
        assertArrayEquals(byteArrayOf(0x08, 0x03, 0x0E), profile.readReferenceTimeInfo(1))
        assertArrayEquals(byteArrayOf(), profile.readReferenceTimeInfo(4))
        assertNull(profile.readReferenceTimeInfo(5))
        profile.setReferenceTimeInfoEnabled(false)
        assertNull(profile.readReferenceTimeInfo())
    }

    @Test
    fun coordinatorServesFreshReadsTracksCallbacksPushesAndShutsDown() {
        val peerA = Any()
        val peerB = Any()
        val sent = mutableListOf<Pair<Any, ByteArray>>()
        var clearCalls = 0
        val transport = object : CtsGattServerTransport {
            override fun notify(peer: Any, value: ByteArray): Boolean {
                sent += peer to value
                return true
            }

            override fun clear() {
                clearCalls++
            }
        }
        var now = ZonedDateTime.of(2026, 5, 13, 14, 30, 45, 0, ZoneOffset.UTC)
        val profile = CtsGattServerProfile()
        val coordinator = CtsGattServerCoordinator(profile, transport) { now }
        assertNull(coordinator.read(UUID.randomUUID(), 0))
        assertEquals(0, coordinator.pushTimeNotification())

        profile.updateServerState(true, message = "Running")
        coordinator.onConnected(peerA)
        coordinator.onConnected(peerB)
        assertTrue(coordinator.writeCccd(peerA, 0, byteArrayOf(1, 0)))
        assertTrue(coordinator.writeCccd(peerB, 0, byteArrayOf(1, 0)))

        val firstRead = coordinator.read(StandardCtsDriver.CHAR_UUID, 0)!!
        now = now.plusMinutes(1)
        val secondRead = coordinator.read(StandardCtsDriver.CHAR_UUID, 0)!!
        assertFalse(firstRead.contentEquals(secondRead))
        assertEquals("2026-05-13T14:31:45Z", profile.status.value.lastServedIso)

        assertEquals(2, coordinator.pushTimeNotification())
        assertEquals(2, sent.size)
        assertTrue(sent.all { it.second.last() == StandardCtsDriver.ADJUST_REASON_MANUAL })
        assertEquals("2026-05-13T14:31:45Z", profile.status.value.lastServedIso)

        coordinator.onDisconnected(peerA)
        assertEquals(1, profile.status.value.subscribedDeviceCount)
        coordinator.shutdown()
        assertEquals(1, clearCalls)
        assertEquals(false, profile.status.value.isRunning)
        assertEquals(0, profile.status.value.connectedDeviceCount)
        assertEquals(0, profile.status.value.subscribedDeviceCount)
        assertNull(profile.status.value.lastServedIso)
        assertEquals("Stopped", profile.status.value.statusMessage)
    }

    private fun assertLocalTimeInfo(zone: ZoneId, standardOffset: Int, daylightOffset: Int) {
        val value = CtsLocalTimeInfo.from(
            ZonedDateTime.of(2026, 1, 15, 12, 0, 0, 0, zone),
        )
        assertEquals(standardOffset, value.standardUtcOffset.toInt())
        assertEquals(daylightOffset, value.daylightSavingOffset.toInt())
    }

    @Test
    fun toggleAddServiceFailureStopsServerAndStaleCallbackDoesNotClobber() {
        val profile = CtsGattServerProfile()
        profile.updateServerState(running = true, advertising = true, message = "Running")
        var stopCalls = 0
        CtsGattServerManager.handleToggleAddServiceFailure(
            stopServer = { stopCalls++ },
            profile = profile,
        )
        assertEquals(1, stopCalls)
        assertFalse(profile.status.value.isRunning)
        assertFalse(profile.status.value.isAdvertising)
        assertEquals("Could not update CTS service", profile.status.value.statusMessage)

        // Stale onServiceAdded from previous server instance must not stop the new server.
        profile.updateServerState(running = true, advertising = false, message = "Running")
        var staleStops = 0
        val handledStale = CtsGattServerManager.handleServiceAddedFailure(
            isActiveServer = false,
            status = BluetoothGatt.GATT_FAILURE,
            serviceUuid = StandardCtsDriver.SERVICE_UUID,
            stopServer = { staleStops++ },
            profile = profile,
        )
        assertFalse(handledStale)
        assertEquals(0, staleStops)
        assertTrue(profile.status.value.isRunning)

        // Active server failure stops cleanly.
        var activeStops = 0
        val handledActive = CtsGattServerManager.handleServiceAddedFailure(
            isActiveServer = true,
            status = BluetoothGatt.GATT_FAILURE,
            serviceUuid = StandardCtsDriver.SERVICE_UUID,
            stopServer = { activeStops++ },
            profile = profile,
        )
        assertTrue(handledActive)
        assertEquals(1, activeStops)
        assertFalse(profile.status.value.isRunning)

        assertFalse(CtsGattServerManager.isServerCallbackActive(isActiveServer = false, isRunning = true))
        assertFalse(CtsGattServerManager.isServerCallbackActive(isActiveServer = true, isRunning = false))
        assertTrue(CtsGattServerManager.isServerCallbackActive(isActiveServer = true, isRunning = true))
    }

    @Test
    fun clearSubscriptionsResetsSubscribedCountWithoutDroppingConnectedCount() {
        val profile = CtsGattServerProfile()
        val peer = Any()
        profile.setConnected(peer, true)
        assertTrue(profile.writeCccd(peer, 0, byteArrayOf(1, 0)))
        assertEquals(1, profile.status.value.connectedDeviceCount)
        assertEquals(1, profile.status.value.subscribedDeviceCount)

        profile.clearSubscriptions()
        assertEquals(1, profile.status.value.connectedDeviceCount)
        assertEquals(0, profile.status.value.subscribedDeviceCount)
        assertTrue(profile.subscribedPeers().isEmpty())
    }
}
