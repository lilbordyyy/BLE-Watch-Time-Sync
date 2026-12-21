package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.driver.DriverConfidence
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.FitCloudDom3Driver
import io.github.lilbordyyy.watchtimesync.driver.KospetT2Driver
import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

class DriverSafetyAndMatchTest {
    private val now = ZonedDateTime.of(2026, 5, 13, 12, 0, 0, 0, ZoneOffset.UTC)

    @Test
    fun pendingDriversCannotWriteSafelyAndThrow() {
        val kospet = KospetT2Driver()
        val dom3 = FitCloudDom3Driver()

        assertEquals(DriverConfidence.PENDING, kospet.confidence)
        assertFalse(kospet.canWriteSafely())
        assertEquals(DriverConfidence.PENDING, dom3.confidence)
        assertFalse(dom3.canWriteSafely())

        assertTrue(runCatching { kospet.buildSyncCommands(now) }.exceptionOrNull() is UnsupportedOperationException)
        assertTrue(runCatching { dom3.buildSyncCommands(now) }.exceptionOrNull() is UnsupportedOperationException)
    }

    @Test
    fun ctsDriverIsPublicSpecAndSafeToWrite() {
        val cts = StandardCtsDriver()
        assertEquals(DriverConfidence.PUBLIC_SPEC, cts.confidence)
        assertTrue(cts.canWriteSafely())
        assertEquals(1, cts.buildSyncCommands(now).size)
    }

    @Test
    fun registrySelectsBestMatchByScore() {
        val tankUuid = UUID.fromString("00005536-0000-1000-8000-00805f9b34fb")
        assertEquals("kospet_tank_t2", DriverRegistry.bestMatch("TANK T2", listOf(tankUuid))?.id)
        assertEquals("swiss_military_dom3", DriverRegistry.bestMatch("Swiss DOM 3", emptyList())?.id)
        assertEquals("swiss_military_dom3", DriverRegistry.bestMatch("SMDOM3", emptyList())?.id)
        assertEquals("cts", DriverRegistry.bestMatch("Generic Watch", listOf(StandardCtsDriver.SERVICE_UUID))?.id)
        assertEquals(null, DriverRegistry.bestMatch("Unknown Device", emptyList()))
    }

    @Test
    fun genericNordicUartAndBatteryDoNotFalseMatchPendingDrivers() {
        val nordicUart = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val batteryService = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")

        assertEquals(0, FitCloudDom3Driver().matchScore("Random UART Sensor", listOf(nordicUart)))
        assertEquals(0, KospetT2Driver().matchScore("Random Battery Device", listOf(batteryService)))
    }
}
