package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.data.applyCompanionPresenceUpdate
import io.github.lilbordyyy.watchtimesync.data.applyStalenessReminderUpdate
import io.github.lilbordyyy.watchtimesync.data.decodeWatchRecord
import io.github.lilbordyyy.watchtimesync.data.encodeWatchRecord
import io.github.lilbordyyy.watchtimesync.data.mergeWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchRecordCodecTest {
    @Test
    fun oldJsonRecordFieldsDecodeWithAutomationDefaultsWithoutAndroidJson() {
        val decoded = decodeWatchRecord(
            mapOf(
                "address" to "AA:BB:CC:DD:EE:01",
                "name" to "Tank T2",
                "driverId" to "kospet_tank_t2",
                "lastSyncedIso" to "2026-01-01T12:00:00Z",
            ),
        )
        assertEquals(SavedWatch(
            "AA:BB:CC:DD:EE:01",
            "Tank T2",
            "kospet_tank_t2",
            "2026-01-01T12:00:00Z",
        ), decoded)
        assertNull(decodeWatchRecord(mapOf("name" to "missing address")))
    }

    @Test
    fun encodeDecodeAndMergePreserveAutomationSettings() {
        val watch = SavedWatch(
            "AA:BB:CC:DD:EE:01",
            "Tank T2",
            "kospet_tank_t2",
            stalenessReminderDays = 14,
            companionPresenceEnabled = true,
        )
        assertEquals(watch, decodeWatchRecord(encodeWatchRecord(watch)))
        val metadataRefresh = mergeWatch(watch, watch.copy(name = "Tank T2 updated"))
        assertEquals(14, metadataRefresh.stalenessReminderDays)
        assertTrue(metadataRefresh.companionPresenceEnabled)
    }

    @Test
    fun automationUpdateHelpersSetAndClearValuesForMatchingAddress() {
        val watch = SavedWatch("AA:BB:CC:DD:EE:01", "Tank T2", "kospet_tank_t2")
        val stale = applyStalenessReminderUpdate(listOf(watch), watch.address, 7).single()
        assertEquals(7, stale.stalenessReminderDays)
        assertNull(applyStalenessReminderUpdate(listOf(stale), watch.address, null).single().stalenessReminderDays)
        val enabled = applyCompanionPresenceUpdate(listOf(watch), watch.address, true).single()
        assertTrue(enabled.companionPresenceEnabled)
        assertFalse(applyCompanionPresenceUpdate(listOf(enabled), watch.address, false).single().companionPresenceEnabled)
    }

    @Test
    fun clampsOutOfRangeOffsetAndPreservesSkipNextDriftSample() {
        val decoded = decodeWatchRecord(
            mapOf(
                "address" to "AA:BB:CC:DD:EE:01",
                "name" to "Tank T2",
                "offsetSeconds" to 99_999,
                "skipNextDriftSample" to true,
            ),
        )!!
        assertEquals(MAX_OFFSET_SECONDS, decoded.offsetSeconds)
        assertTrue(decoded.skipNextDriftSample)

        val decodedLow = decodeWatchRecord(
            mapOf(
                "address" to "AA:BB:CC:DD:EE:02",
                "offsetSeconds" to -99_999,
            ),
        )!!
        assertEquals(MIN_OFFSET_SECONDS, decodedLow.offsetSeconds)
        assertFalse(decodedLow.skipNextDriftSample)

        val merged = mergeWatch(decoded, decoded.copy(skipNextDriftSample = false))
        assertTrue(merged.skipNextDriftSample)

        val encoded = encodeWatchRecord(
            decoded.copy(
                driftHistory = listOf(
                    WatchDriftSample("2026-01-01T00:00:00Z", Double.NaN),
                    WatchDriftSample("2026-01-01T00:01:00Z", Double.POSITIVE_INFINITY),
                    WatchDriftSample("2026-01-01T00:02:00Z", 1.5),
                ),
            ),
        )
        assertEquals(true, encoded["skipNextDriftSample"])
        @Suppress("UNCHECKED_CAST")
        val history = encoded["driftHistory"] as List<Map<String, Any>>
        assertEquals(1, history.size)
        assertEquals(1.5, history.single()["driftSeconds"])
    }
}
