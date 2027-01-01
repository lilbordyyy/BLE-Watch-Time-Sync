package io.github.lilbordyyy.watchtimesync

import android.bluetooth.BluetoothGattCharacteristic
import io.github.lilbordyyy.watchtimesync.ble.BleManager
import io.github.lilbordyyy.watchtimesync.driver.KospetT2Driver
import io.github.lilbordyyy.watchtimesync.driver.StandardCtsDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class StandardCtsDriverTest {
    private val driver = StandardCtsDriver()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun encodeStandardTimestamp() {
        val dt = ZonedDateTime.of(2026, 5, 13, 14, 30, 45, 500_000_000, ZoneOffset.ofHours(6))
        val payload = driver.encodeTimePayload(dt)
        assertEquals(10, payload.size)
        assertEquals("ea07050d0e1e2d038001", payload.toHex())
    }

    @Test
    fun encodeLeapDay() {
        val dt = ZonedDateTime.of(2024, 2, 29, 12, 0, 0, 0, ZoneOffset.UTC)
        assertEquals("e807021d0c0000040001", driver.encodeTimePayload(dt).toHex())
    }

    @Test
    fun encodeMidnight() {
        val dt = ZonedDateTime.of(2026, 1, 5, 0, 0, 0, 0, ZoneOffset.UTC)
        assertEquals("ea070105000000010001", driver.encodeTimePayload(dt).toHex())
    }

    @Test
    fun encodeEndOfDay() {
        val dt = ZonedDateTime.of(2026, 12, 26, 23, 59, 59, 999_999_000, ZoneOffset.UTC)
        assertEquals("ea070c1a173b3b06ff01", driver.encodeTimePayload(dt).toHex())
    }

    @Test
    fun encodeSundayIsoWeekday() {
        val dt = ZonedDateTime.of(2026, 12, 27, 8, 15, 0, 0, ZoneOffset.UTC)
        assertEquals(7, dt.dayOfWeek.value)
        assertEquals("ea070c1b080f00070001", driver.encodeTimePayload(dt).toHex())
    }

    @Test
    fun decodesWatchTimeCalculatesSignedDriftAndEncodesLocalTimeInfo() {
        val now = ZonedDateTime.parse("2026-05-13T14:30:45Z")
        val ahead = now.plusSeconds(4)
        val payload = driver.encodeTimePayload(ahead)
        assertEquals(ahead.toLocalDateTime(), StandardCtsDriver.decodeTimePayload(payload))
        assertEquals(4.0, StandardCtsDriver.calculateDriftSeconds(payload, now), 0.001)
        assertEquals(
            -12.0,
            StandardCtsDriver.calculateDriftSeconds(driver.encodeTimePayload(now.minusSeconds(12)), now),
            0.001,
        )

        val summerNewYork = ZonedDateTime.of(2026, 7, 15, 12, 0, 0, 0, ZoneId.of("America/New_York"))
        assertArrayEquals(byteArrayOf(0xEC.toByte(), 0x04), StandardCtsDriver.encodeLocalTimeInfo(summerNewYork))
        assertEquals(
            "00002a14-0000-1000-8000-00805f9b34fb",
            StandardCtsDriver.REFERENCE_TIME_INFO_CHAR_UUID.toString(),
        )
        assertEquals(
            true,
            BleManager.selectCtsLocalTimeWriteWithResponse(BluetoothGattCharacteristic.PROPERTY_WRITE),
        )
        assertEquals(
            false,
            BleManager.selectCtsLocalTimeWriteWithResponse(
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            ),
        )
        assertNull(
            BleManager.selectCtsLocalTimeWriteWithResponse(BluetoothGattCharacteristic.PROPERTY_READ),
        )
    }

    @Test
    fun rejectsOutOfRangeYears() {
        val negativeYear = ZonedDateTime.of(-1, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
        val tooLate = ZonedDateTime.of(65536, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
        assertTrue(runCatching { driver.encodeTimePayload(negativeYear) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { driver.encodeTimePayload(tooLate) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun decodeTimePayloadRejectsInvalidLengthAndZeroMonthOrDay() {
        assertTrue(runCatching { StandardCtsDriver.decodeTimePayload(ByteArray(9)) }.exceptionOrNull() is IllegalArgumentException)
        val zeroYear = byteArrayOf(0x00, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01)
        val year1581 = byteArrayOf(0x2D, 0x06, 0x01, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01)
        val zeroMonth = byteArrayOf(0xEA.toByte(), 0x07, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01)
        val zeroDay = byteArrayOf(0xEA.toByte(), 0x07, 0x01, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01)
        assertTrue(runCatching { StandardCtsDriver.decodeTimePayload(zeroYear) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { StandardCtsDriver.decodeTimePayload(year1581) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { StandardCtsDriver.decodeTimePayload(zeroMonth) }.isFailure)
        assertTrue(runCatching { StandardCtsDriver.decodeTimePayload(zeroDay) }.isFailure)
    }

    @Test
    fun calculateDriftSecondsHandlesOver300YearDeltaWithoutOverflow() {
        val now = ZonedDateTime.of(2026, 5, 13, 14, 30, 45, 0, ZoneOffset.UTC)
        val farFuture = ZonedDateTime.of(2400, 5, 13, 14, 30, 45, 500_000_000, ZoneOffset.UTC)
        val payload = driver.encodeTimePayload(farFuture)
        val drift = StandardCtsDriver.calculateDriftSeconds(payload, now)
        assertTrue(drift.isFinite())
        assertTrue(drift > 300.0 * 365.0 * 86_400.0)
    }

    @Test
    fun optionalGattStepToleratesErrorsAndTimeoutsButRethrowsCancellation() = runTest {
        BleManager.runOptionalGattStep { throw IllegalStateException("0x2A0F rejected") }
        BleManager.runOptionalGattStep {
            withTimeout(10L) { delay(500L) }
        }
        val cancelResult = runCatching {
            BleManager.runOptionalGattStep { throw CancellationException("cancelled") }
        }
        assertTrue(cancelResult.exceptionOrNull() is CancellationException)
    }

    @Test
    fun resolveCommandWriteWithResponseHonorsCtsPropertiesAndRejectsReadOnly() {
        val now = ZonedDateTime.parse("2026-05-13T14:30:45Z")
        val ctsCmd = driver.buildSyncCommands(now).single()

        assertTrue(
            BleManager.resolveCommandWriteWithResponse(
                driver = driver,
                cmd = ctsCmd,
                characteristicProperties = BluetoothGattCharacteristic.PROPERTY_WRITE,
            ),
        )
        assertTrue(
            BleManager.resolveCommandWriteWithResponse(
                driver = driver,
                cmd = ctsCmd,
                characteristicProperties = BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            ),
        )
        assertFalse(
            BleManager.resolveCommandWriteWithResponse(
                driver = driver,
                cmd = ctsCmd,
                characteristicProperties = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            ),
        )

        val readOnlyError = runCatching {
            BleManager.resolveCommandWriteWithResponse(
                driver = driver,
                cmd = ctsCmd,
                characteristicProperties = BluetoothGattCharacteristic.PROPERTY_READ,
            )
        }.exceptionOrNull()
        assertTrue(readOnlyError is IllegalStateException)
        assertTrue(readOnlyError?.message?.contains("not writable", ignoreCase = true) == true)

        val kospet = KospetT2Driver()
        val kospetCmd = kospet.buildSyncCommands(now).single()
        assertTrue(
            BleManager.resolveCommandWriteWithResponse(
                driver = kospet,
                cmd = kospetCmd,
                characteristicProperties = BluetoothGattCharacteristic.PROPERTY_READ,
            ),
        )
    }
}
