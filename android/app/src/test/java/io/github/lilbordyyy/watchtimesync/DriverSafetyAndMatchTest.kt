package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleManager
import io.github.lilbordyyy.watchtimesync.driver.DriverConfidence
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import io.github.lilbordyyy.watchtimesync.driver.KospetT2Driver
import io.github.lilbordyyy.watchtimesync.driver.SmFitDom3Driver
import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

class DriverSafetyAndMatchTest {
    private val now = ZonedDateTime.of(2026, 5, 13, 12, 0, 0, 0, ZoneOffset.UTC)

    private class PendingTestDriver : WatchDriver {
        override val id: String = "pending_test"
        override val displayName: String = "Pending Test Watch"
        override val confidence: DriverConfidence = DriverConfidence.PENDING
        override val serviceUuids: List<UUID> = emptyList()

        override fun matchScore(name: String?, advertisedUuids: List<UUID>): Int = 0

        override fun encodeTimePayload(now: ZonedDateTime): ByteArray {
            throw UnsupportedOperationException("Protocol pending capture")
        }

        override fun buildSyncCommands(now: ZonedDateTime): List<GattWriteCommand> {
            throw UnsupportedOperationException("Protocol pending capture")
        }
    }

    @Test
    fun pendingDriverRemainsBlockedFromWriting() {
        val pending = PendingTestDriver()
        assertEquals(DriverConfidence.PENDING, pending.confidence)
        assertFalse(pending.canWriteSafely())
        assertTrue(runCatching { pending.buildSyncCommands(now) }.exceptionOrNull() is UnsupportedOperationException)
    }

    @Test
    fun registeredDriversHaveExpectedConfidenceAndCanWrite() {
        val cts = StandardCtsDriver()
        val kospet = KospetT2Driver()
        val dom3 = SmFitDom3Driver()

        assertEquals(DriverConfidence.PUBLIC_SPEC, cts.confidence)
        assertTrue(cts.canWriteSafely())
        assertEquals(1, cts.buildSyncCommands(now).size)

        assertEquals(DriverConfidence.VERIFIED, kospet.confidence)
        assertTrue(kospet.canWriteSafely())
        assertEquals(1, kospet.buildSyncCommands(now).size)

        assertEquals(DriverConfidence.VERIFIED, dom3.confidence)
        assertTrue(dom3.canWriteSafely())
        assertEquals(2, dom3.buildSyncCommands(now).size)
    }

    @Test
    fun registrySelectsBestMatchByScore() {
        val tankUuid = UUID.fromString("00005536-0000-1000-8000-00805f9b34fb")
        assertEquals("kospet_tank_t2", DriverRegistry.bestMatch("TANK T2", listOf(tankUuid))?.id)
        assertEquals("sm_fit_dom3", DriverRegistry.bestMatch("Swiss DOM 3", emptyList())?.id)
        assertEquals("sm_fit_dom3", DriverRegistry.bestMatch("SMDOM3", emptyList())?.id)
        assertEquals("cts", DriverRegistry.bestMatch("Generic Watch", listOf(StandardCtsDriver.SERVICE_UUID))?.id)
        assertEquals(null, DriverRegistry.bestMatch("Unknown Device", emptyList()))
    }

    @Test
    fun genericNordicUartAndBatteryDoNotFalseMatchVendorDrivers() {
        val nordicUart = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val batteryService = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")

        assertEquals(0, SmFitDom3Driver().matchScore("Random UART Sensor", listOf(nordicUart)))
        assertEquals(0, KospetT2Driver().matchScore("Random Battery Device", listOf(batteryService)))
    }

    @Test
    fun mergeScanResultPreservesNameUnionsUuidsAndKeepsMatch() {
        val tankUuid = KospetT2Driver.ADVERTISED_SERVICE_UUID
        val batteryUuid = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")

        val first = BleManager.mergeScanResult(
            existing = null,
            address = "AA:BB:CC:DD:EE:FF",
            name = "TANK T2",
            rssi = -60,
            uuids = listOf(tankUuid),
        )
        assertEquals("TANK T2", first.name)
        assertEquals(-60, first.rssi)
        assertEquals(listOf(tankUuid), first.advertisedUuids)
        assertEquals("kospet_tank_t2", first.matchedDriverId)

        // Follow-up packet omits name and tank UUID, adds battery UUID and updates RSSI.
        val second = BleManager.mergeScanResult(
            existing = first,
            address = "AA:BB:CC:DD:EE:FF",
            name = "(unnamed)",
            rssi = -52,
            uuids = listOf(batteryUuid, tankUuid),
        )
        assertEquals("TANK T2", second.name)
        assertEquals(-52, second.rssi)
        assertEquals(listOf(tankUuid, batteryUuid), second.advertisedUuids)
        assertEquals("kospet_tank_t2", second.matchedDriverId)
    }
}
