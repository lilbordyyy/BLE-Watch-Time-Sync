package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleCommandQueue
import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class BleCommandQueueTest {
    private val service = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
    private val char = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")

    @Test
    fun runsCommandsStrictlyFifoWithPacing() = runTest {
        val commands = listOf(
            GattWriteCommand(service, char, byteArrayOf(0x01), true),
            GattWriteCommand(service, char, byteArrayOf(0x02), true),
            GattWriteCommand(service, char, byteArrayOf(0x03), false),
        )

        val queue = BleCommandQueue(pacingDelayMs = 60L, commandTimeoutMs = 2_000L)
        val seen = mutableListOf<Byte>()
        val timestamps = mutableListOf<Long>()

        queue.runAll(commands) { cmd ->
            seen += cmd.payload.first()
            timestamps += testScheduler.currentTime
        }

        assertEquals(listOf<Byte>(0x01, 0x02, 0x03), seen)
        assertTrue(timestamps[1] - timestamps[0] >= 60L)
        assertTrue(timestamps[2] - timestamps[1] >= 60L)
    }

    @Test
    fun timesOutSlowCommand() = runTest {
        val queue = BleCommandQueue(pacingDelayMs = 0L, commandTimeoutMs = 100L)
        val cmd = listOf(GattWriteCommand(service, char, byteArrayOf(0x01), true))

        val error = runCatching {
            queue.runAll(cmd) {
                delay(500L)
            }
        }.exceptionOrNull()

        assertTrue(error is TimeoutCancellationException)
    }

    @Test
    fun serializesConcurrentRunAllCalls() = runTest {
        val queue = BleCommandQueue(pacingDelayMs = 0L, commandTimeoutMs = 2_000L)
        val trace = mutableListOf<String>()

        val first = async {
            queue.runAll(listOf(GattWriteCommand(service, char, byteArrayOf(0x01), true))) {
                trace += "A-start"
                delay(100L)
                trace += "A-end"
            }
        }
        val second = async {
            queue.runAll(listOf(GattWriteCommand(service, char, byteArrayOf(0x02), true))) {
                trace += "B-start"
                delay(50L)
                trace += "B-end"
            }
        }

        first.await()
        second.await()
        assertEquals(listOf("A-start", "A-end", "B-start", "B-end"), trace)
    }
}
