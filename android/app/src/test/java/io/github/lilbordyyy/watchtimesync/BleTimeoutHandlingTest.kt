package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleTimeoutHandlingTest {
    @Test
    fun awaitWithTimeoutReturnsValueBeforeDeadline() = runTest {
        val result = BleManager.awaitWithTimeout(500L, "timed out") {
            delay(50L)
            42
        }

        assertEquals(42, result)
    }

    @Test
    fun awaitWithTimeoutThrowsIllegalStateOnTimeout() = runTest {
        val error = runCatching {
            BleManager.awaitWithTimeout(100L, "GATT connection timed out") {
                delay(500L)
                "unreachable"
            }
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertFalse(error is CancellationException)
        assertEquals("GATT connection timed out", error?.message)
    }

    @Test
    fun awaitWithTimeoutRethrowsExternalCancellation() = runTest {
        val entered = CompletableDeferred<Unit>()
        var caught: Throwable? = null
        val job = launch {
            try {
                BleManager.awaitWithTimeout(5_000L, "GATT connection timed out") {
                    entered.complete(Unit)
                    delay(10_000L)
                    "ok"
                }
            } catch (t: Throwable) {
                caught = t
            }
        }

        entered.await()
        job.cancelAndJoin()
        assertTrue(caught is CancellationException)
        assertFalse(caught is TimeoutCancellationException)
    }

    @Test
    fun readOptionalBatteryPercentDecodesUnsignedByte() = runTest {
        assertEquals(82, BleManager.readOptionalBatteryPercent { byteArrayOf(82) })
        assertEquals(255, BleManager.readOptionalBatteryPercent { byteArrayOf(0xFF.toByte()) })
        assertNull(BleManager.readOptionalBatteryPercent { byteArrayOf() })
        assertNull(BleManager.readOptionalBatteryPercent { null })
    }

    @Test
    fun readOptionalBatteryPercentReturnsNullOnTimeout() = runTest {
        val result = BleManager.readOptionalBatteryPercent {
            withTimeout(100L) {
                delay(500L)
                byteArrayOf(50)
            }
        }

        assertNull(result)
    }

    @Test
    fun readOptionalBatteryPercentReturnsNullOnException() = runTest {
        val result = BleManager.readOptionalBatteryPercent {
            throw IllegalStateException("read failed")
        }

        assertNull(result)
    }

    @Test
    fun readOptionalBatteryPercentRethrowsRegularCancellation() = runTest {
        val error = runCatching {
            BleManager.readOptionalBatteryPercent {
                throw CancellationException("activity destroyed")
            }
        }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertFalse(error is TimeoutCancellationException)
    }
}
