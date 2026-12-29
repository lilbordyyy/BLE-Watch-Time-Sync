package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.driver.DriverConfidence
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import io.github.lilbordyyy.watchtimesync.driver.GattWriteCommand
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime
import java.util.UUID

class SyncWatchesTileStateTest {
    private val pendingDriver = object : WatchDriver {
        override val id = "pending"
        override val displayName = "Pending"
        override val confidence = DriverConfidence.PENDING
        override val serviceUuids = emptyList<UUID>()
        override fun matchScore(name: String?, advertisedUuids: List<UUID>) = 0
        override fun encodeTimePayload(now: ZonedDateTime) = ByteArray(0)
        override fun buildSyncCommands(now: ZonedDateTime) = emptyList<GattWriteCommand>()
    }

    @Test
    fun readyStateCountsOnlySafelyWritableMatchesAndPluralizesSubtitle() {
        val single = SyncWatchesTileState.resolve(
            bluetoothReady = true,
            savedWatches = listOf(
                SavedWatch("A", "CTS", "cts"),
                SavedWatch("B", "Pending", "pending"),
                SavedWatch("C", "Mystery", null),
            ),
            driverLookup = { id ->
                if (id == "pending") pendingDriver else DriverRegistry.findById(id)
            },
        )
        assertTrue(single.isAvailable)
        assertEquals(1, single.syncableCount)
        assertEquals("1 watch ready", single.subtitle)

        val multiple = SyncWatchesTileState.resolve(
            bluetoothReady = true,
            savedWatches = listOf(
                SavedWatch("A", "TANK T2", "kospet_tank_t2"),
                SavedWatch("B", "Swiss DOM 3", "sm_fit_dom3"),
                SavedWatch("C", "Pending", "pending"),
            ),
            driverLookup = { id ->
                if (id == "pending") pendingDriver else DriverRegistry.findById(id)
            },
        )
        assertTrue(multiple.isAvailable)
        assertEquals(2, multiple.syncableCount)
        assertEquals("2 watches ready", multiple.subtitle)
    }

    @Test
    fun bluetoothOffEmptyListAndNonWritableWatchesAreUnavailable() {
        val watch = SavedWatch("A", "CTS", "cts")
        val bluetoothOff = SyncWatchesTileState.resolve(
            bluetoothReady = false,
            savedWatches = listOf(watch),
            driverLookup = DriverRegistry::findById,
        )
        val noSavedWatches = SyncWatchesTileState.resolve(
            bluetoothReady = true,
            savedWatches = emptyList(),
            driverLookup = DriverRegistry::findById,
        )
        val noMatches = SyncWatchesTileState.resolve(
            bluetoothReady = true,
            savedWatches = listOf(
                SavedWatch("B", "Unknown", null),
                SavedWatch("C", "Pending", "pending"),
            ),
            driverLookup = { id ->
                if (id == "pending") pendingDriver else DriverRegistry.findById(id)
            },
        )

        assertFalse(bluetoothOff.isAvailable)
        assertEquals("Bluetooth off", bluetoothOff.subtitle)
        assertFalse(noSavedWatches.isAvailable)
        assertEquals("No saved watches", noSavedWatches.subtitle)
        assertFalse(noMatches.isAvailable)
        assertEquals("No syncable watches", noMatches.subtitle)
    }

    @Test
    fun syncAllActionMatcherAcceptsOnlyActionSyncAll() {
        assertTrue(MainActivity.isSyncAllAction(MainActivity.ACTION_SYNC_ALL))
        assertFalse(MainActivity.isSyncAllAction(null))
        assertFalse(MainActivity.isSyncAllAction("android.intent.action.MAIN"))
    }
}
