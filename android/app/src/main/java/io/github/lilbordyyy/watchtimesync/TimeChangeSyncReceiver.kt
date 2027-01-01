package io.github.lilbordyyy.watchtimesync

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import java.time.Instant
import java.time.ZoneId

class TimeChangeSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val rules = zone.rules
        val offset = rules.getOffset(now)
        val hasSyncableWatches = WatchStore(context).loadWatches().any { watch ->
            watch.driverId?.let { DriverRegistry.findById(it)?.canWriteSafely() } == true
        }
        val stateStore = SyncTriggerStore(context)
        val previousState = stateStore.loadState()
        val result = evaluateTimeChangeTrigger(
            action = intent.action.orEmpty(),
            state = previousState,
            nowEpochSeconds = now.epochSecond,
            timezoneId = zone.id,
            utcOffsetSeconds = offset.totalSeconds,
            daylightSaving = rules.isDaylightSavings(now),
            hasSyncableWatches = hasSyncableWatches,
        )
        val posted = if (result.shouldNotify) {
            SyncNotificationHelper.postTimezoneChanged(context)
        } else {
            false
        }
        stateStore.saveEvaluationState(applyNotificationPostOutcome(previousState, result, posted))
        SyncNotificationHelper.checkAndNotifyStalenessReminders(context, now.epochSecond)
        requestWidgetUpdate(context)
    }

    companion object {
        internal fun applyNotificationPostOutcome(
            previousState: SyncTriggerState,
            result: TimeChangeTriggerResult,
            posted: Boolean,
        ): SyncTriggerState = if (result.shouldNotify && !posted) {
            result.state.copy(
                lastTimezoneNotificationEpochSeconds = previousState.lastTimezoneNotificationEpochSeconds,
            )
        } else {
            result.state
        }

        fun requestWidgetUpdate(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, WatchSyncWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val update = Intent(context, WatchSyncWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            context.sendBroadcast(update)
        }
    }
}
