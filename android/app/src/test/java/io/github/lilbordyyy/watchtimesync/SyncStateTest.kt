package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.SyncStage
import io.github.lilbordyyy.watchtimesync.ble.SyncState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncStateTest {
    @Test
    fun syncingAndBatchMessagesIncludeStagesAndProgress() {
        assertEquals(
            "Watch: Enabling notifications",
            SyncState.Syncing("Watch", SyncStage.ENABLING_NOTIFICATIONS).message,
        )
        assertEquals(
            "Watch: Confirm pairing on watch",
            SyncState.Syncing("Watch", SyncStage.CONFIRM_PAIRING).message,
        )
        assertEquals(
            "Syncing 2/4: Watch - Writing time",
            SyncState.Syncing(
                "Watch",
                SyncStage.WRITING_TIME,
                batchIndex = 2,
                batchTotal = 4,
            ).message,
        )
        assertEquals("Synced 2/2", SyncState.BatchSynced(2, 2, 0).message)
        assertEquals("Synced 1/2 (1 failed)", SyncState.BatchSynced(1, 2, 1).message)
        assertEquals("Synced 2/2 (1 skipped)", SyncState.BatchSynced(2, 2, 0, skipped = 1).message)
        assertEquals(
            "Synced 1/2 (1 failed, 2 skipped)",
            SyncState.BatchSynced(1, 2, 1, skipped = 2).message,
        )
    }

    @Test
    fun busyIncludesInFlightSyncAndScanning() {
        assertTrue(SyncState.Scanning.isBusy)
        assertTrue(SyncState.Syncing("Watch").isBusy)
        assertTrue(SyncState.Connecting("Watch").isBusy)
        assertFalse(SyncState.Idle.isBusy)
        assertFalse(SyncState.BatchSynced(1, 1, 0).isBusy)
        assertFalse(SyncState.Error("Failed").isBusy)
    }
}
