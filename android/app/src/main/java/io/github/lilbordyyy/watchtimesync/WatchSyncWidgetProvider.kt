package io.github.lilbordyyy.watchtimesync

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.view.View
import android.widget.RemoteViews
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import java.time.Instant

class WatchSyncWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        val watches = WatchStore(context).loadWatches()
        val now = Instant.now().epochSecond
        val policyState = WatchSyncWidgetState.resolve(
            watches = watches,
            nowEpochSeconds = now,
            canWriteSafely = { watch ->
                watch.driverId?.let { DriverRegistry.findById(it)?.canWriteSafely() } == true
            },
        )
        val triggerStore = SyncTriggerStore(context)
        findStaleWatches(watches, now).forEach { watch ->
            if (shouldPostStalenessReminder(
                    watch = watch,
                    nowEpochSeconds = now,
                    lastReminderEpochSeconds = triggerStore.lastStalenessReminderEpochSeconds(watch.address),
                ) && SyncNotificationHelper.postStalenessReminder(context, watch)
            ) {
                triggerStore.recordStalenessReminder(watch.address, now)
            }
        }

        val displayLines = policyState.watchLines.ifEmpty { listOf("No saved watches") }
        appWidgetIds.forEach { id ->
            val views = RemoteViews(context.packageName, R.layout.widget_watch_sync)
            val lineIds = listOf(
                R.id.widget_watch_line_1,
                R.id.widget_watch_line_2,
                R.id.widget_watch_line_3,
            )
            lineIds.forEachIndexed { index, viewId ->
                val line = displayLines.getOrNull(index)
                views.setTextViewText(viewId, line.orEmpty())
                views.setViewVisibility(
                    viewId,
                    if (line == null) View.GONE else View.VISIBLE,
                )
            }
            views.setTextViewText(R.id.widget_sync_all_button, "Sync All")
            views.setBoolean(R.id.widget_sync_all_button, "setEnabled", policyState.syncAllReady)
            val pendingIntent = PendingIntent.getActivity(
                context,
                id,
                MainActivity.createSyncAllIntent(context, fromNewTask = true),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_sync_all_button, pendingIntent)
            manager.updateAppWidget(id, views)
        }
    }
}
