package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SyncAutomationPolicyTest {
    private val now = Instant.parse("2026-01-08T12:00:00Z").epochSecond

    @Test
    fun timezoneAndDstChangesAreDetectedAndCooldownIsApplied() {
        val baseline = SyncTriggerState(
            timezoneAlertsEnabled = true,
            lastTimezoneId = "Europe/London",
            lastUtcOffsetSeconds = 0,
            lastDaylightSavings = false,
        )
        val dstShift = evaluateTimeChangeTrigger(
            action = ACTION_TIMEZONE_CHANGED,
            state = baseline,
            nowEpochSeconds = now,
            timezoneId = "Europe/London",
            utcOffsetSeconds = 3600,
            daylightSaving = true,
        )
        assertTrue(dstShift.timezoneChanged)
        assertTrue(dstShift.daylightSavingShift)
        assertTrue(dstShift.shouldNotify)
        assertEquals(now, dstShift.state.lastTimezoneChangeEpochSeconds)
        assertEquals(now, dstShift.state.lastTimezoneNotificationEpochSeconds)

        val cooledDown = evaluateTimeChangeTrigger(
            action = ACTION_TIME_SET,
            state = dstShift.state.copy(lastUtcOffsetSeconds = 3600),
            nowEpochSeconds = now + 60,
            timezoneId = "Europe/Paris",
            utcOffsetSeconds = 7200,
            daylightSaving = true,
        )
        assertTrue(cooledDown.timezoneChanged)
        assertFalse(cooledDown.shouldNotify)
        assertEquals(now + 60, cooledDown.state.lastTimezoneChangeEpochSeconds)
        assertEquals(now, cooledDown.state.lastTimezoneNotificationEpochSeconds)
    }

    @Test
    fun firstTimezoneEventNotifiesWhenSyncableWatchExistsAndSuppressesWhenNone() {
        val emptyState = SyncTriggerState(timezoneAlertsEnabled = true)
        val notified = evaluateTimeChangeTrigger(
            action = ACTION_TIMEZONE_CHANGED,
            state = emptyState,
            nowEpochSeconds = now,
            timezoneId = "Asia/Tokyo",
            utcOffsetSeconds = 9 * 3600,
            daylightSaving = false,
            hasSyncableWatches = true,
        )
        assertTrue(notified.timezoneChanged)
        assertTrue(notified.shouldNotify)

        val suppressed = evaluateTimeChangeTrigger(
            action = ACTION_TIMEZONE_CHANGED,
            state = emptyState,
            nowEpochSeconds = now,
            timezoneId = "Asia/Tokyo",
            utcOffsetSeconds = 9 * 3600,
            daylightSaving = false,
            hasSyncableWatches = false,
        )
        assertTrue(suppressed.timezoneChanged)
        assertFalse(suppressed.shouldNotify)
        assertEquals(now, suppressed.state.lastTimezoneChangeEpochSeconds)
    }

    @Test
    fun timeSetDetectsOffsetChangesAndUnknownActionsDoNotMutateState() {
        val baseline = SyncTriggerState(
            timezoneAlertsEnabled = true,
            lastTimezoneId = "Etc/UTC",
            lastUtcOffsetSeconds = 0,
            lastDaylightSavings = false,
        )
        val changed = evaluateTimeChangeTrigger(
            ACTION_TIME_SET,
            baseline,
            now,
            "Etc/UTC",
            3600,
            false,
        )
        assertTrue(changed.shouldNotify)
        assertFalse(changed.daylightSavingShift)

        val ignored = evaluateTimeChangeTrigger(
            "other",
            baseline,
            now,
            "Europe/London",
            3600,
            true,
        )
        assertEquals(baseline, ignored.state)
        assertFalse(ignored.timezoneChanged)
    }

    @Test
    fun staleRemindersRequireThresholdAndRespectPerWatchCooldown() {
        val old = SavedWatch(
            "AA:BB:CC:DD:EE:01",
            "Tank T2",
            "kospet_tank_t2",
            "2026-01-01T12:00:00Z",
            stalenessReminderDays = 7,
        )
        val fresh = old.copy(address = "AA:BB:CC:DD:EE:02", lastSyncedIso = "2026-01-04T12:00:00Z")
        val disabled = old.copy(address = "AA:BB:CC:DD:EE:03", stalenessReminderDays = null)
        val neverSynced = old.copy(address = "AA:BB:CC:DD:EE:04", lastSyncedIso = null)
        assertEquals(listOf(old), findStaleWatches(listOf(old, fresh, disabled, neverSynced), now))
        val unsyncable = old.copy(address = "AA:BB:CC:DD:EE:05", driverId = "pending_watch")
        assertEquals(
            listOf(old),
            findStaleWatches(listOf(old, unsyncable), now) { it.driverId != "pending_watch" },
        )
        assertTrue(shouldPostStalenessReminder(old, now, null))
        assertFalse(shouldPostStalenessReminder(old, now, now - 60))
        assertTrue(shouldPostStalenessReminder(old, now, now - 25 * 60 * 60))
    }

    @Test
    fun notificationCooldownIsNotConsumedWhenPostingFailsWhileBaselineUpdates() {
        val previous = SyncTriggerState(
            timezoneAlertsEnabled = true,
            lastTimezoneNotificationEpochSeconds = 1_000L,
            lastTimezoneId = "Europe/London",
            lastUtcOffsetSeconds = 0,
            lastDaylightSavings = false,
        )
        val result = evaluateTimeChangeTrigger(
            action = ACTION_TIMEZONE_CHANGED,
            state = previous,
            nowEpochSeconds = now,
            timezoneId = "Europe/Paris",
            utcOffsetSeconds = 3_600,
            daylightSaving = false,
        )
        assertTrue(result.shouldNotify)

        val failedPostState = TimeChangeSyncReceiver.applyNotificationPostOutcome(previous, result, posted = false)
        assertEquals(1_000L, failedPostState.lastTimezoneNotificationEpochSeconds)
        assertEquals("Europe/Paris", failedPostState.lastTimezoneId)
        assertEquals(3_600, failedPostState.lastUtcOffsetSeconds)
        assertEquals(now, failedPostState.lastTimezoneChangeEpochSeconds)

        val succeededPostState = TimeChangeSyncReceiver.applyNotificationPostOutcome(previous, result, posted = true)
        assertEquals(now, succeededPostState.lastTimezoneNotificationEpochSeconds)
    }

    @Test
    fun presenceSyncRequiresOptInAndSafeDriverButTimezoneChangeBypassesCooldown() {
        val syncedAt = now - 60
        val optedIn = SavedWatch(
            "AA:BB:CC:DD:EE:01",
            "Tank T2",
            "kospet_tank_t2",
            companionPresenceEnabled = true,
        )
        assertFalse(evaluatePresenceAutoSync(optedIn.copy(companionPresenceEnabled = false), true, now, null, null))
        assertFalse(evaluatePresenceAutoSync(optedIn, false, now, null, null))
        assertFalse(evaluatePresenceAutoSync(optedIn, true, now, syncedAt, null))
        assertTrue(evaluatePresenceAutoSync(optedIn, true, now, syncedAt, syncedAt + 1))
        assertTrue(evaluatePresenceAutoSync(optedIn, true, now, now - 12 * 60 * 60, null))
    }

    @Test
    fun relativeAgeAndWidgetStateAreStableAndLimitedToThreeWatches() {
        assertEquals("Never synced", formatRelativeSyncAge(null, now))
        assertEquals("Just now", formatRelativeSyncAge(Instant.ofEpochSecond(now - 59).toString(), now))
        assertEquals("5m ago", formatRelativeSyncAge(Instant.ofEpochSecond(now - 5 * 60L).toString(), now))
        assertEquals("3h ago", formatRelativeSyncAge(Instant.ofEpochSecond(now - 3 * 60 * 60L).toString(), now))
        assertEquals("2d ago", formatRelativeSyncAge(Instant.ofEpochSecond(now - 2 * 24 * 60 * 60L).toString(), now))

        val watches = (1..4).map { index ->
            SavedWatch("AA:BB:CC:DD:EE:0$index", "Watch $index", "driver")
        }
        val state = WatchSyncWidgetState.resolve(watches, now) { it.driverId == "driver" }
        assertEquals(3, state.watchLines.size)
        assertEquals("Watch 1 \u00B7 Never synced", state.watchLines.first())
        assertEquals(4, state.syncableCount)
        assertTrue(state.syncAllReady)
        assertTrue(WatchSyncWidgetState.resolve(watches.take(1), now) { true }.syncAllReady)
        assertFalse(WatchSyncWidgetState.resolve(watches.take(1), now) { false }.syncAllReady)
    }
}
