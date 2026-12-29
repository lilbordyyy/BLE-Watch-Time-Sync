package io.github.lilbordyyy.watchtimesync.data

import android.content.Context
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import org.json.JSONArray
import org.json.JSONObject

class WatchStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadWatches(): List<SavedWatch> {
        val raw = prefs.getString(KEY_WATCHES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val parsed = runCatching {
                        val obj = arr.getJSONObject(i)
                        decodeWatchRecord(
                            mapOf(
                                "address" to obj.optString("address").takeUnless { it == "null" },
                                "name" to obj.optString("name", "(unnamed)"),
                                "driverId" to obj.optString("driverId"),
                                "lastSyncedIso" to obj.optString("lastSyncedIso"),
                                "stalenessReminderDays" to if (obj.has("stalenessReminderDays") &&
                                    !obj.isNull("stalenessReminderDays")
                                ) {
                                    obj.optInt("stalenessReminderDays")
                                } else {
                                    null
                                },
                                "companionPresenceEnabled" to obj.optBoolean("companionPresenceEnabled", false),
                            ),
                        )
                    }.getOrNull()
                    if (parsed != null) {
                        add(parsed)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveWatches(watches: List<SavedWatch>) {
        val arr = JSONArray()
        for (watch in watches) {
            arr.put(JSONObject(encodeWatchRecord(watch)))
        }
        prefs.edit().putString(KEY_WATCHES, arr.toString()).apply()
    }

    fun upsertWatch(watch: SavedWatch): List<SavedWatch> {
        val current = loadWatches()
        val index = current.indexOfFirst { it.address.equals(watch.address, ignoreCase = true) }
        val updated = if (index >= 0) {
            val existing = current[index]
            current.toMutableList().apply { set(index, mergeWatch(existing, watch)) }
        } else {
            current.plus(watch)
        }
        saveWatches(updated)
        return updated
    }

    fun removeWatch(address: String): List<SavedWatch> {
        val updated = loadWatches().filterNot { it.address.equals(address, ignoreCase = true) }
        saveWatches(updated)
        return updated
    }

    fun markSynced(address: String, timestampIso: String): List<SavedWatch> {
        val updated = loadWatches().map { watch ->
            if (watch.address.equals(address, ignoreCase = true)) {
                watch.copy(lastSyncedIso = timestampIso)
            } else {
                watch
            }
        }
        saveWatches(updated)
        return updated
    }

    fun updateStalenessReminder(address: String, days: Int?): List<SavedWatch> {
        val updated = applyStalenessReminderUpdate(loadWatches(), address, days)
        saveWatches(updated)
        return updated
    }

    fun updateCompanionPresence(address: String, enabled: Boolean): List<SavedWatch> {
        val updated = applyCompanionPresenceUpdate(loadWatches(), address, enabled)
        saveWatches(updated)
        return updated
    }

    companion object {
        private const val PREFS_NAME = "watch_timesync_prefs"
        private const val KEY_WATCHES = "saved_watches"
    }
}
