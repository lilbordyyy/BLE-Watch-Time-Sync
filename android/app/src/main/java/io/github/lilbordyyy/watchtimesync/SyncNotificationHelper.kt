package io.github.lilbordyyy.watchtimesync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.data.WatchStore
import io.github.lilbordyyy.watchtimesync.driver.DriverRegistry
import java.time.Instant

object SyncNotificationHelper {
    private const val CHANNEL_ID = "sync_reminders"
    private const val TIMEZONE_NOTIFICATION_ID = 6501
    private const val STALENESS_NOTIFICATION_ID_BASE = 6600
    private val stalenessLock = Any()

    fun postTimezoneChanged(context: Context): Boolean = post(
        context = context,
        id = TIMEZONE_NOTIFICATION_ID,
        title = "Watch time may need updating",
        message = "Your time zone or daylight-saving offset changed. Sync your saved watches.",
    )

    fun postStalenessReminder(context: Context, watch: SavedWatch): Boolean = post(
        context = context,
        id = STALENESS_NOTIFICATION_ID_BASE + watch.address.uppercase().hashCode().and(0x7fff),
        title = "Time sync reminder",
        message = "${watch.name} has not been synced recently.",
    )

    fun checkAndNotifyStalenessReminders(
        context: Context,
        nowEpochSeconds: Long = Instant.now().epochSecond,
    ): Int = synchronized(stalenessLock) {
        val watches = WatchStore(context).loadWatches()
        val triggerStore = SyncTriggerStore(context)
        var posted = 0
        findStaleWatches(
            watches = watches,
            nowEpochSeconds = nowEpochSeconds,
            canWriteSafely = { watch ->
                watch.driverId?.let { DriverRegistry.findById(it)?.canWriteSafely() } == true
            },
        ).forEach { watch ->
            if (shouldPostStalenessReminder(
                    watch = watch,
                    nowEpochSeconds = nowEpochSeconds,
                    lastReminderEpochSeconds = triggerStore.lastStalenessReminderEpochSeconds(watch.address),
                ) && postStalenessReminder(context, watch)
            ) {
                triggerStore.recordStalenessReminder(watch.address, nowEpochSeconds)
                posted++
            }
        }
        posted
    }

    private fun post(context: Context, id: Int, title: String, message: String): Boolean {
        if (!notificationsAllowed(context)) return false
        createChannel(context)
        val intent = MainActivity.createSyncAllIntent(context, fromNewTask = true)
        val pendingIntent = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_sync_watches)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_qs_sync_watches, "Sync All", pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(context).notify(id, notification)
        return true
    }

    private fun notificationsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Watch sync reminders",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }
}
