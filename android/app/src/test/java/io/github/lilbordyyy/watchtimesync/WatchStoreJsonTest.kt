package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchStoreJsonTest {
    @Test
    fun decodesLegacyRecordWithDefaultsAndRoundTripsAllFields() {
        val legacyRecord = mapOf(
            "address" to "AA:BB",
            "name" to "Watch",
            "driverId" to "cts",
            "lastSyncedIso" to "2026-01-01T00:00:00Z",
        )
        val watch = WatchStore.decodeWatchRecord(legacyRecord)!!
        assertNull(watch.timeZoneId)
        assertEquals(0, watch.offsetSeconds)
        assertEquals(emptyList<WatchDriftSample>(), watch.driftHistory)

        val enriched = watch.copy(
            timeZoneId = "Asia/Tokyo",
            offsetSeconds = 90,
            driftHistory = listOf(
                WatchDriftSample("2026-01-03T00:00:00Z", 4.2, elapsedSinceLastSyncSeconds = 172_800L),
            ),
        )
        val roundTripped = WatchStore.decodeWatchRecord(WatchStore.encodeWatchRecord(enriched))
        assertEquals(enriched, roundTripped)
    }

    @Test
    fun upsertMergeKeepsPolicyAndDriftWhenNewScanHasDefaults() {
        val prior = SavedWatch(
            address = "AA:BB",
            name = "Watch",
            driverId = "cts",
            timeZoneId = "Asia/Tokyo",
            offsetSeconds = 120,
            driftHistory = listOf(WatchDriftSample("2026-01-01T00:00:00Z", 2.0)),
        )
        val scanned = SavedWatch(address = "AA:BB", name = "(unnamed)", driverId = null)
        val merged = WatchStore.mergeWatch(prior, scanned)
        assertEquals("Watch", merged.name)
        assertEquals("cts", merged.driverId)
        assertEquals("Asia/Tokyo", merged.timeZoneId)
        assertEquals(120, merged.offsetSeconds)
        assertEquals(prior.driftHistory, merged.driftHistory)
    }

    @Test
    fun driftHistoryIsCappedAtTwentySamplesAndPolicyUpdatesTargetAddress() {
        val history = (0..24).map { index ->
            WatchDriftSample("2026-01-01T00:00:${"%02d".format(index)}Z", index.toDouble())
        }
        val watch = SavedWatch("AA:BB", "Watch", "cts", driftHistory = history)
        val decoded = WatchStore.decodeWatchRecord(WatchStore.encodeWatchRecord(watch))!!
        assertEquals(20, decoded.driftHistory.size)
        assertEquals(5.0, decoded.driftHistory.first().driftSeconds, 0.001)
        assertEquals(24.0, decoded.driftHistory.last().driftSeconds, 0.001)

        val updated = WatchStore.applyTimePolicyUpdate(listOf(decoded), "aa:bb", "UTC", -300).single()
        assertEquals("UTC", updated.timeZoneId)
        assertEquals(-300, updated.offsetSeconds)

        val appended = WatchStore.appendDriftSample(
            listOf(updated),
            "aa:bb",
            WatchDriftSample("2026-01-02T00:00:00Z", -1.5, elapsedSinceLastSyncSeconds = 86_400L),
        ).single()
        assertEquals(20, appended.driftHistory.size)
        assertEquals(-1.5, appended.driftHistory.last().driftSeconds, 0.001)
        assertEquals(86_400L, appended.driftHistory.last().elapsedSinceLastSyncSeconds)
    }

    @Test
    fun parseAndEncodeWatchesRoundTripsFullSchemaAndHandlesExplicitJsonNulls() {
        val watch = SavedWatch(
            address = "AA:BB:CC:DD:EE:01",
            name = "Tank T2",
            driverId = "kospet_tank_t2",
            lastSyncedIso = "2026-05-10T10:00:00Z",
            stalenessReminderDays = 7,
            companionPresenceEnabled = true,
            timeZoneId = "Asia/Tokyo",
            offsetSeconds = 120,
            driftHistory = listOf(
                WatchDriftSample("2026-05-10T10:00:00Z", 2.5, elapsedSinceLastSyncSeconds = 86_400L),
            ),
        )
        val encoded = WatchStore.encodeWatches(listOf(watch))
        assertEquals(listOf(watch), WatchStore.parseWatches(encoded))

        // Explicit JSON nulls must not decode as literal "null" strings; malformed entry is skipped.
        val rawWithNullsAndBadEntry = """
            [
              {
                "address": "AA:BB:CC:DD:EE:02",
                "name": null,
                "driverId": null,
                "lastSyncedIso": null,
                "timeZoneId": null,
                "stalenessReminderDays": null,
                "driftHistory": null
              },
              {
                "name": "Missing Address"
              },
              "not-an-object"
            ]
        """.trimIndent()
        val parsed = WatchStore.parseWatches(rawWithNullsAndBadEntry)
        assertEquals(1, parsed.size)
        val cleaned = parsed.single()
        assertEquals("AA:BB:CC:DD:EE:02", cleaned.address)
        assertEquals("(unnamed)", cleaned.name)
        assertNull(cleaned.driverId)
        assertNull(cleaned.lastSyncedIso)
        assertNull(cleaned.timeZoneId)
        assertNull(cleaned.stalenessReminderDays)
        assertEquals(emptyList<WatchDriftSample>(), cleaned.driftHistory)
    }
}
