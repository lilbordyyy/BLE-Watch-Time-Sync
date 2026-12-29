package io.github.lilbordyyy.watchtimesync

import android.content.ComponentName
import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

object SyncShortcuts {
    fun publish(context: Context) {
        val intent = MainActivity.createSyncAllIntent(context)
        val shortcut = ShortcutInfoCompat.Builder(context, SHORTCUT_ID)
            .setShortLabel("Sync All Watches")
            .setLongLabel("Sync All Saved Watches")
            .setIcon(IconCompat.createWithResource(context, R.drawable.ic_qs_sync_watches))
            .setActivity(ComponentName(context, MainActivity::class.java))
            .setIntent(intent)
            .build()
        ShortcutManagerCompat.setDynamicShortcuts(context, listOf(shortcut))
    }

    private const val SHORTCUT_ID = "sync_all_watches"
}
