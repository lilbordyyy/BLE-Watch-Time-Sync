package io.github.lilbordyyy.watchtimesync.data

import android.content.Context
import io.github.lilbordyyy.watchtimesync.WatchDriftSample
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import org.json.JSONArray
import org.json.JSONObject

class WatchStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadWatches(): List<SavedWatch> = synchronized(processLock) {
        val raw = prefs.getString(KEY_WATCHES, null) ?: return emptyList()
        parseWatches(raw)
    }

    fun saveWatches(watches: List<SavedWatch>) = synchronized(processLock) {
        prefs.edit().putString(KEY_WATCHES, encodeWatches(watches)).apply()
    }

    fun upsertWatch(watch: SavedWatch): List<SavedWatch> = synchronized(processLock) {
        val current = loadWatches()
        val index = current.indexOfFirst { it.address.equals(watch.address, ignoreCase = true) }
        val updated = if (index >= 0) {
            val existing = current[index]
            current.toMutableList().apply { set(index, mergeWatch(existing, watch)) }
        } else {
            current.plus(watch)
        }
        saveWatches(updated)
        updated
    }

    fun removeWatch(address: String): List<SavedWatch> = synchronized(processLock) {
        val updated = loadWatches().filterNot { it.address.equals(address, ignoreCase = true) }
        saveWatches(updated)
        updated
    }

    fun markSynced(
        address: String,
        timestampIso: String,
        driftSample: WatchDriftSample? = null,
    ): List<SavedWatch> = synchronized(processLock) {
        val updated = applySyncResult(loadWatches(), address, timestampIso, driftSample = driftSample)
        saveWatches(updated)
        updated
    }

    fun updateStalenessReminder(address: String, days: Int?): List<SavedWatch> = synchronized(processLock) {
        val updated = applyStalenessReminderUpdate(loadWatches(), address, days)
        saveWatches(updated)
        updated
    }

    fun updateCompanionPresence(address: String, enabled: Boolean): List<SavedWatch> = synchronized(processLock) {
        val updated = applyCompanionPresenceUpdate(loadWatches(), address, enabled)
        saveWatches(updated)
        updated
    }

    fun updateTimePolicy(
        address: String,
        timeZoneId: String?,
        offsetSeconds: Int,
    ): List<SavedWatch> = synchronized(processLock) {
        applyTimePolicyUpdate(loadWatches(), address, timeZoneId, offsetSeconds)
            .also(::saveWatches)
    }

    fun recordDriftSample(address: String, sample: WatchDriftSample): List<SavedWatch> = synchronized(processLock) {
        appendDriftSample(loadWatches(), address, sample).also(::saveWatches)
    }

    companion object {
        private const val PREFS_NAME = "watch_timesync_prefs"
        private const val KEY_WATCHES = "saved_watches"
        private val processLock = Any()
        internal const val MAX_DRIFT_SAMPLES = io.github.lilbordyyy.watchtimesync.data.MAX_DRIFT_SAMPLES

        internal fun mergeWatch(existing: SavedWatch, incoming: SavedWatch): SavedWatch =
            io.github.lilbordyyy.watchtimesync.data.mergeWatch(existing, incoming)

        internal fun applySyncResult(
            watches: List<SavedWatch>,
            address: String,
            timestampIso: String,
            driftSample: WatchDriftSample? = null,
        ): List<SavedWatch> = watches.map { watch ->
            if (watch.address.equals(address, ignoreCase = true)) {
                val validSample = driftSample?.takeIf { it.driftSeconds.isFinite() }
                watch.copy(
                    lastSyncedIso = timestampIso,
                    skipNextDriftSample = false,
                    driftHistory = if (validSample != null) {
                        (watch.driftHistory + validSample).takeLast(MAX_DRIFT_SAMPLES)
                    } else {
                        watch.driftHistory
                    },
                )
            } else {
                watch
            }
        }

        internal fun applyTimePolicyUpdate(
            watches: List<SavedWatch>,
            address: String,
            timeZoneId: String?,
            offsetSeconds: Int,
        ): List<SavedWatch> = watches.map { watch ->
            if (watch.address.equals(address, ignoreCase = true)) {
                val policyChanged = timeZoneId != watch.timeZoneId || offsetSeconds != watch.offsetSeconds
                watch.copy(
                    timeZoneId = timeZoneId,
                    offsetSeconds = offsetSeconds,
                    skipNextDriftSample = watch.skipNextDriftSample || policyChanged,
                )
            } else {
                watch
            }
        }

        internal fun appendDriftSample(
            watches: List<SavedWatch>,
            address: String,
            sample: WatchDriftSample,
        ): List<SavedWatch> {
            if (!sample.driftSeconds.isFinite()) return watches
            return watches.map { watch ->
                if (watch.address.equals(address, ignoreCase = true)) {
                    watch.copy(driftHistory = (watch.driftHistory + sample).takeLast(MAX_DRIFT_SAMPLES))
                } else {
                    watch
                }
            }
        }

        internal fun decodeWatchRecord(fields: Map<String, Any?>): SavedWatch? =
            io.github.lilbordyyy.watchtimesync.data.decodeWatchRecord(fields)

        internal fun encodeWatchRecord(watch: SavedWatch): Map<String, Any> =
            io.github.lilbordyyy.watchtimesync.data.encodeWatchRecord(watch)

        private fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
            if (!has(key) || isNull(key)) fallback else optString(key, fallback)

        internal fun parseWatches(raw: String): List<SavedWatch> = runCatching {
            val arr = JSONArray(raw)
            buildList<SavedWatch> {
                for (i in 0 until arr.length()) {
                    val parsed: SavedWatch? = runCatching<SavedWatch?> {
                        val obj = arr.getJSONObject(i)
                        val historyList: List<Map<String, Any?>>? =
                            if (!obj.has("driftHistory") || obj.isNull("driftHistory")) {
                                null
                            } else {
                                obj.optJSONArray("driftHistory")?.let { history ->
                                    buildList<Map<String, Any?>> {
                                        for (index in 0 until history.length()) {
                                            val sample = history.optJSONObject(index) ?: continue
                                            add(
                                                buildMap<String, Any?> {
                                                    put("timestampIso", sample.optNonNullString("timestampIso"))
                                                    put("driftSeconds", sample.optDouble("driftSeconds", Double.NaN))
                                                    if (sample.has("elapsedSinceLastSyncSeconds") &&
                                                        !sample.isNull("elapsedSinceLastSyncSeconds")
                                                    ) {
                                                        put(
                                                            "elapsedSinceLastSyncSeconds",
                                                            sample.optLong("elapsedSinceLastSyncSeconds", -1L),
                                                        )
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        decodeWatchRecord(
                            mapOf<String, Any?>(
                                "address" to obj.optNonNullString("address"),
                                "name" to obj.optNonNullString("name", "(unnamed)"),
                                "driverId" to obj.optNonNullString("driverId"),
                                "lastSyncedIso" to obj.optNonNullString("lastSyncedIso"),
                                "stalenessReminderDays" to if (obj.has("stalenessReminderDays") &&
                                    !obj.isNull("stalenessReminderDays")
                                ) {
                                    obj.optInt("stalenessReminderDays")
                                } else {
                                    null
                                },
                                "companionPresenceEnabled" to obj.optBoolean("companionPresenceEnabled", false),
                                "timeZoneId" to obj.optNonNullString("timeZoneId"),
                                "offsetSeconds" to obj.optInt("offsetSeconds", 0),
                                "skipNextDriftSample" to obj.optBoolean("skipNextDriftSample", false),
                                "driftHistory" to historyList,
                            ),
                        )
                    }.getOrNull()
                    if (parsed != null) add(parsed)
                }
            }
        }.getOrDefault(emptyList())

        internal fun encodeWatches(watches: List<SavedWatch>): String {
            val arr = JSONArray()
            for (watch in watches) {
                val record = encodeWatchRecord(watch)
                val obj = JSONObject()
                    .put("address", record["address"])
                    .put("name", record["name"])
                    .put("driverId", record["driverId"])
                    .put("lastSyncedIso", record["lastSyncedIso"])
                    .put("companionPresenceEnabled", record["companionPresenceEnabled"])
                    .apply {
                        record["stalenessReminderDays"]?.let { put("stalenessReminderDays", it) }
                    }
                    .put("timeZoneId", record["timeZoneId"])
                    .put("offsetSeconds", record["offsetSeconds"])
                    .put("skipNextDriftSample", record["skipNextDriftSample"])
                    .put(
                        "driftHistory",
                        JSONArray().apply {
                            @Suppress("UNCHECKED_CAST")
                            val samples = record["driftHistory"] as List<Map<String, Any>>
                            samples.forEach { sample ->
                                val sampleObj = JSONObject()
                                    .put("timestampIso", sample["timestampIso"])
                                    .put("driftSeconds", sample["driftSeconds"])
                                sample["elapsedSinceLastSyncSeconds"]?.let {
                                    sampleObj.put("elapsedSinceLastSyncSeconds", it)
                                }
                                put(sampleObj)
                            }
                        },
                    )
                arr.put(obj)
            }
            return arr.toString()
        }
    }
}
