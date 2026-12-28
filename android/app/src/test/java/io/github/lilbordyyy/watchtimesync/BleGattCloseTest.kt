package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class BleGattCloseTest {
    @Test
    fun closeGattSafelyWaitsForDisconnectBeforeClosing() = runTest {
        val events = mutableListOf<String>()

        BleManager.closeGattSafely(
            isDisconnected = { false },
            disconnect = { events += "disconnect" },
            awaitDisconnected = { timeoutMs ->
                events += "await:$timeoutMs"
                delay(100L)
                events += "disconnected"
            },
            close = { events += "close" },
        )

        assertEquals(
            listOf(
                "disconnect",
                "await:${BleManager.DISCONNECT_TIMEOUT_MS}",
                "disconnected",
                "close",
            ),
            events,
        )
    }

    @Test
    fun closeGattSafelySkipsDisconnectAndWaitWhenAlreadyDisconnected() = runTest {
        val events = mutableListOf<String>()

        BleManager.closeGattSafely(
            isDisconnected = { true },
            disconnect = { events += "disconnect" },
            awaitDisconnected = { events += "await" },
            close = { events += "close" },
        )

        assertEquals(listOf("close"), events)
    }

    @Test
    fun closeGattSafelyStillClosesWhenAwaitThrows() = runTest {
        val events = mutableListOf<String>()

        BleManager.closeGattSafely(
            isDisconnected = { false },
            disconnect = { events += "disconnect" },
            awaitDisconnected = {
                events += "await"
                throw IllegalStateException("timeout")
            },
            close = { events += "close" },
        )

        assertEquals(listOf("disconnect", "await", "close"), events)
    }

    @Test
    fun closeGattSafelySkipsAwaitWhenDisconnectThrows() = runTest {
        val events = mutableListOf<String>()

        BleManager.closeGattSafely(
            isDisconnected = { false },
            disconnect = {
                events += "disconnect"
                throw IllegalStateException("dead binder")
            },
            awaitDisconnected = { events += "await" },
            close = { events += "close" },
        )

        assertEquals(listOf("disconnect", "close"), events)
    }

    @Test
    fun closeGattSafelyCompletesWaitUnderOuterCancellation() = runTest {
        val entered = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val job = launch {
            try {
                entered.complete(Unit)
                delay(10_000L)
            } finally {
                BleManager.closeGattSafely(
                    isDisconnected = { false },
                    disconnect = { events += "disconnect" },
                    awaitDisconnected = {
                        events += "await"
                        delay(50L)
                        events += "disconnected"
                    },
                    close = { events += "close" },
                )
            }
        }

        entered.await()
        job.cancelAndJoin()
        assertEquals(listOf("disconnect", "await", "disconnected", "close"), events)
    }
}
