package io.github.lilbordyyy.watchtimesync

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
import java.time.ZoneId

class SyncTriggerStore(context: Context) : SyncAutomationSettings {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun loadState(): SyncTriggerState = SyncTriggerState(
        timezoneAlertsEnabled = preferences.getBoolean(KEY_TIMEZONE_ALERTS_ENABLED, false),
        lastTimezoneChangeEpochSeconds = preferences.getLongOrNull(KEY_LAST_TIMEZONE_CHANGE),
        lastTimezoneNotificationEpochSeconds = preferences.getLongOrNull(KEY_LAST_TIMEZONE_NOTIFICATION),
        lastTimezoneId = preferences.getString(KEY_TIMEZONE_ID, null),
        lastUtcOffsetSeconds = preferences.getIntOrNull(KEY_UTC_OFFSET),
        lastDaylightSavings = preferences.getBooleanOrNull(KEY_DAYLIGHT_SAVING),
    )

    fun saveState(state: SyncTriggerState) {
        preferences.edit()
            .putBoolean(KEY_TIMEZONE_ALERTS_ENABLED, state.timezoneAlertsEnabled)
            .putEvaluationState(state)
            .apply()
    }

    fun saveEvaluationState(state: SyncTriggerState) {
        preferences.edit().putEvaluationState(state).apply()
    }

    private fun SharedPreferences.Editor.putEvaluationState(state: SyncTriggerState): SharedPreferences.Editor =
        putNullableLong(KEY_LAST_TIMEZONE_CHANGE, state.lastTimezoneChangeEpochSeconds)
            .putNullableLong(KEY_LAST_TIMEZONE_NOTIFICATION, state.lastTimezoneNotificationEpochSeconds)
            .putString(KEY_TIMEZONE_ID, state.lastTimezoneId)
            .putNullableInt(KEY_UTC_OFFSET, state.lastUtcOffsetSeconds)
            .putNullableBoolean(KEY_DAYLIGHT_SAVING, state.lastDaylightSavings)

    override fun isTimezoneAlertsEnabled(): Boolean = loadState().timezoneAlertsEnabled

    override fun setTimezoneAlertsEnabled(enabled: Boolean) {
        val editor = preferences.edit().putBoolean(KEY_TIMEZONE_ALERTS_ENABLED, enabled)
        if (enabled && preferences.getString(KEY_TIMEZONE_ID, null) == null) {
            val now = Instant.now()
            val zone = ZoneId.systemDefault()
            val rules = zone.rules
            editor
                .putString(KEY_TIMEZONE_ID, zone.id)
                .putInt(KEY_UTC_OFFSET, rules.getOffset(now).totalSeconds)
                .putBoolean(KEY_DAYLIGHT_SAVING, rules.isDaylightSavings(now))
        }
        editor.apply()
    }

    fun lastStalenessReminderEpochSeconds(address: String): Long? =
        preferences.getLongOrNull(stalenessReminderKey(address))

    fun recordStalenessReminder(address: String, epochSeconds: Long) {
        preferences.edit().putLong(stalenessReminderKey(address), epochSeconds).apply()
    }

    fun removeStalenessReminder(address: String) {
        preferences.edit().remove(stalenessReminderKey(address)).apply()
    }

    private fun stalenessReminderKey(address: String): String =
        "$KEY_STALENESS_REMINDER_PREFIX${address.uppercase()}"

    private fun SharedPreferences.getLongOrNull(key: String): Long? =
        if (contains(key)) getLong(key, 0L) else null

    private fun SharedPreferences.getIntOrNull(key: String): Int? =
        if (contains(key)) getInt(key, 0) else null

    private fun SharedPreferences.getBooleanOrNull(key: String): Boolean? =
        if (contains(key)) getBoolean(key, false) else null

    private fun android.content.SharedPreferences.Editor.putNullableLong(
        key: String,
        value: Long?,
    ): android.content.SharedPreferences.Editor = if (value == null) remove(key) else putLong(key, value)

    private fun android.content.SharedPreferences.Editor.putNullableInt(
        key: String,
        value: Int?,
    ): android.content.SharedPreferences.Editor = if (value == null) remove(key) else putInt(key, value)

    private fun android.content.SharedPreferences.Editor.putNullableBoolean(
        key: String,
        value: Boolean?,
    ): android.content.SharedPreferences.Editor = if (value == null) remove(key) else putBoolean(key, value)

    companion object {
        private const val PREFERENCES_NAME = "sync_trigger_preferences"
        private const val KEY_TIMEZONE_ALERTS_ENABLED = "timezone_alerts_enabled"
        private const val KEY_LAST_TIMEZONE_CHANGE = "last_timezone_change_epoch_seconds"
        private const val KEY_LAST_TIMEZONE_NOTIFICATION = "last_timezone_notification_epoch_seconds"
        private const val KEY_TIMEZONE_ID = "timezone_id"
        private const val KEY_UTC_OFFSET = "utc_offset_seconds"
        private const val KEY_DAYLIGHT_SAVING = "daylight_saving"
        private const val KEY_STALENESS_REMINDER_PREFIX = "staleness_reminder_"
    }
}
