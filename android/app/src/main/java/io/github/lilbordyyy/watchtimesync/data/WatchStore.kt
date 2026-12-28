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
                        val driverId = obj.optString("driverId").ifBlank { null }
                        val lastSyncedIso = obj.optString("lastSyncedIso").ifBlank { null }
                        SavedWatch(
                            address = obj.getString("address"),
                            name = obj.optString("name", "(unnamed)"),
                            driverId = driverId,
                            lastSyncedIso = lastSyncedIso,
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
            val obj = JSONObject()
                .put("address", watch.address)
                .put("name", watch.name)
                .put("driverId", watch.driverId.orEmpty())
                .put("lastSyncedIso", watch.lastSyncedIso.orEmpty())
            arr.put(obj)
        }
        prefs.edit().putString(KEY_WATCHES, arr.toString()).apply()
    }

    fun upsertWatch(watch: SavedWatch): List<SavedWatch> {
        val current = loadWatches()
        val index = current.indexOfFirst { it.address.equals(watch.address, ignoreCase = true) }
        val updated = if (index >= 0) {
            val existing = current[index]
            val mergedName = if (watch.name == "(unnamed)" && existing.name != "(unnamed)") {
                existing.name
            } else {
                watch.name
            }
            val merged = watch.copy(
                name = mergedName,
                driverId = watch.driverId ?: existing.driverId,
                lastSyncedIso = watch.lastSyncedIso ?: existing.lastSyncedIso,
            )
            current.toMutableList().apply { set(index, merged) }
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

    companion object {
        private const val PREFS_NAME = "watch_timesync_prefs"
        private const val KEY_WATCHES = "saved_watches"
    }
}
