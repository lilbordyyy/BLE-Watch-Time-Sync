package io.github.lilbordyyy.watchtimesync.ble

import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Pure-Kotlin FIFO BLE command queue with pacing delay and per-command timeout.
 * Unit-testable without Android hardware.
 */
class BleCommandQueue(
    private val pacingDelayMs: Long = 60L,
    private val commandTimeoutMs: Long = 5_000L,
) {
    private val mutex = Mutex()

    suspend fun runAll(
        commands: List<GattWriteCommand>,
        writer: suspend (GattWriteCommand) -> Unit,
    ) {
        mutex.withLock {
            commands.forEachIndexed { index, command ->
                withTimeout(commandTimeoutMs) {
                    writer(command)
                }
                if (pacingDelayMs > 0 && index < commands.lastIndex) {
                    delay(pacingDelayMs)
                }
            }
        }
    }
}
