package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleCommandQueue
import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class BleCommandQueueTest {
    @Test
    fun runsCommandsStrictlyFifoWithPacing() = runTest {
        val service = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
        val char = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")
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
}
