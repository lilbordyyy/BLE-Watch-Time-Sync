package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

data class SyncTriggerState(
    val timezoneAlertsEnabled: Boolean = false,
    val lastTimezoneChangeEpochSeconds: Long? = null,
    val lastTimezoneNotificationEpochSeconds: Long? = null,
    val lastTimezoneId: String? = null,
    val lastUtcOffsetSeconds: Int? = null,
    val lastDaylightSavings: Boolean? = null,
    val timezoneCooldownHours: Int = DEFAULT_TIMEZONE_COOLDOWN_HOURS,
) {
    companion object {
        const val DEFAULT_TIMEZONE_COOLDOWN_HOURS = 12
    }
}

data class TimeChangeTriggerResult(
    val state: SyncTriggerState,
    val timezoneChanged: Boolean,
    val daylightSavingShift: Boolean,
    val shouldNotify: Boolean,
)

fun evaluateTimeChangeTrigger(
    action: String,
    state: SyncTriggerState,
    nowEpochSeconds: Long,
    timezoneId: String,
    utcOffsetSeconds: Int,
    daylightSaving: Boolean,
    hasSyncableWatches: Boolean = true,
    cooldownHours: Int = state.timezoneCooldownHours,
): TimeChangeTriggerResult {
    if (action != ACTION_TIMEZONE_CHANGED && action != ACTION_TIME_SET) {
        return TimeChangeTriggerResult(state, false, false, false)
    }

    val hasBaseline = state.lastTimezoneId != null ||
        state.lastUtcOffsetSeconds != null ||
        state.lastDaylightSavings != null
    val zoneChanged = state.lastTimezoneId != null && state.lastTimezoneId != timezoneId
    val offsetChanged = state.lastUtcOffsetSeconds != null &&
        state.lastUtcOffsetSeconds != utcOffsetSeconds
    val dstChanged = state.lastDaylightSavings != null &&
        state.lastDaylightSavings != daylightSaving
    val firstTimezoneEvent = !hasBaseline && action == ACTION_TIMEZONE_CHANGED
    val changed = firstTimezoneEvent || zoneChanged || offsetChanged || dstChanged
    val wasInCooldown = state.lastTimezoneNotificationEpochSeconds?.let { last ->
        nowEpochSeconds - last < cooldownHours.coerceAtLeast(0) * SECONDS_PER_HOUR
    } ?: false
    val shouldNotify = changed &&
        hasSyncableWatches &&
        state.timezoneAlertsEnabled &&
        !wasInCooldown
    val newState = state.copy(
        lastTimezoneChangeEpochSeconds = if (changed) {
            nowEpochSeconds
        } else {
            state.lastTimezoneChangeEpochSeconds
        },
        lastTimezoneNotificationEpochSeconds = if (shouldNotify) {
            nowEpochSeconds
        } else {
            state.lastTimezoneNotificationEpochSeconds
        },
        lastTimezoneId = timezoneId,
        lastUtcOffsetSeconds = utcOffsetSeconds,
        lastDaylightSavings = daylightSaving,
    )
    return TimeChangeTriggerResult(
        state = newState,
        timezoneChanged = changed,
        daylightSavingShift = dstChanged,
        shouldNotify = shouldNotify,
    )
}

fun findStaleWatches(
    watches: List<SavedWatch>,
    nowEpochSeconds: Long,
    canWriteSafely: (SavedWatch) -> Boolean = { true },
): List<SavedWatch> = watches.filter { watch ->
    val days = watch.stalenessReminderDays
    val lastSynced = watch.lastSyncedIso?.toEpochSecondsOrNull()
    canWriteSafely(watch) && days != null && days > 0 && lastSynced != null &&
        nowEpochSeconds - lastSynced >= days.toLong() * SECONDS_PER_DAY
}

fun shouldPostStalenessReminder(
    watch: SavedWatch,
    nowEpochSeconds: Long,
    lastReminderEpochSeconds: Long?,
    cooldownHours: Int = DEFAULT_STALENESS_COOLDOWN_HOURS,
): Boolean {
    if (watch !in findStaleWatches(listOf(watch), nowEpochSeconds)) return false
    return lastReminderEpochSeconds?.let { last ->
        nowEpochSeconds - last >= cooldownHours.coerceAtLeast(0) * SECONDS_PER_HOUR
    } ?: true
}

fun evaluatePresenceAutoSync(
    watch: SavedWatch,
    driverCanWriteSafely: Boolean,
    nowEpochSeconds: Long,
    lastSyncedEpochSeconds: Long?,
    lastTimezoneChangeEpochSeconds: Long?,
    cooldownHours: Int = DEFAULT_PRESENCE_COOLDOWN_HOURS,
): Boolean {
    if (!watch.companionPresenceEnabled || !driverCanWriteSafely) return false
    if (lastSyncedEpochSeconds == null) return true
    if (lastTimezoneChangeEpochSeconds != null &&
        lastTimezoneChangeEpochSeconds > lastSyncedEpochSeconds
    ) {
        return true
    }
    return nowEpochSeconds - lastSyncedEpochSeconds >=
        cooldownHours.coerceAtLeast(0) * SECONDS_PER_HOUR
}

fun formatRelativeSyncAge(lastSyncedIso: String?, nowEpochSeconds: Long): String {
    val syncedAt = lastSyncedIso?.toEpochSecondsOrNull() ?: return "Never synced"
    val ageSeconds = (nowEpochSeconds - syncedAt).coerceAtLeast(0)
    return when {
        ageSeconds < 60 -> "Just now"
        ageSeconds < SECONDS_PER_HOUR -> "${ageSeconds / 60}m ago"
        ageSeconds < SECONDS_PER_DAY -> "${ageSeconds / SECONDS_PER_HOUR}h ago"
        else -> "${ageSeconds / SECONDS_PER_DAY}d ago"
    }
}

data class WatchSyncWidgetState(
    val watchLines: List<String>,
    val syncableCount: Int,
    val syncAllReady: Boolean,
) {
    companion object {
        fun resolve(
            watches: List<SavedWatch>,
            nowEpochSeconds: Long,
            canWriteSafely: (SavedWatch) -> Boolean,
        ): WatchSyncWidgetState {
            val syncableCount = watches.count(canWriteSafely)
            return WatchSyncWidgetState(
                watchLines = watches.take(MAX_WIDGET_WATCH_LINES).map { watch ->
                    "${watch.name} \u00B7 ${formatRelativeSyncAge(watch.lastSyncedIso, nowEpochSeconds)}"
                },
                syncableCount = syncableCount,
                syncAllReady = syncableCount >= 1,
            )
        }

        const val MAX_WIDGET_WATCH_LINES = 3
    }
}

internal fun String.toEpochSecondsOrNull(): Long? {
    return try {
        ZonedDateTime.parse(this).toEpochSecond()
    } catch (_: DateTimeParseException) {
        try {
            OffsetDateTime.parse(this).toEpochSecond()
        } catch (_: DateTimeParseException) {
            try {
                Instant.parse(this).epochSecond
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }
}

const val ACTION_TIMEZONE_CHANGED = "android.intent.action.TIMEZONE_CHANGED"
const val ACTION_TIME_SET = "android.intent.action.TIME_SET"
private const val SECONDS_PER_HOUR = 60L * 60L
private const val SECONDS_PER_DAY = 24L * SECONDS_PER_HOUR
private const val DEFAULT_STALENESS_COOLDOWN_HOURS = 24
private const val DEFAULT_PRESENCE_COOLDOWN_HOURS = 12
