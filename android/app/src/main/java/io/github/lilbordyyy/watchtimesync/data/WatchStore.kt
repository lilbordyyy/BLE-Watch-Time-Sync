package io.github.lilbordyyy.watchtimesync.data

import android.content.Context
import io.github.lilbordyyy.watchtimesync.WatchDriftSample
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import org.json.JSONArray
import org.json.JSONObject

class WatchStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadWatches(): List<SavedWatch> {
        val raw = prefs.getString(KEY_WATCHES, null) ?: return emptyList()
        return parseWatches(raw)
    }

    fun saveWatches(watches: List<SavedWatch>) {
        prefs.edit().putString(KEY_WATCHES, encodeWatches(watches)).apply()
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
        val updated = applySyncResult(loadWatches(), address, timestampIso, driftSample = null)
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

    fun updateTimePolicy(
        address: String,
        timeZoneId: String?,
        offsetSeconds: Int,
    ): List<SavedWatch> = applyTimePolicyUpdate(loadWatches(), address, timeZoneId, offsetSeconds)
        .also(::saveWatches)

    fun recordDriftSample(address: String, sample: WatchDriftSample): List<SavedWatch> =
        appendDriftSample(loadWatches(), address, sample).also(::saveWatches)

    companion object {
        private const val PREFS_NAME = "watch_timesync_prefs"
        private const val KEY_WATCHES = "saved_watches"
        internal const val MAX_DRIFT_SAMPLES = 20

        internal fun mergeWatch(existing: SavedWatch, incoming: SavedWatch): SavedWatch {
            val mergedName = if (incoming.name == "(unnamed)" && existing.name != "(unnamed)") {
                existing.name
            } else {
                incoming.name
            }
            return incoming.copy(
                name = mergedName,
                driverId = incoming.driverId ?: existing.driverId,
                lastSyncedIso = incoming.lastSyncedIso ?: existing.lastSyncedIso,
                stalenessReminderDays = incoming.stalenessReminderDays ?: existing.stalenessReminderDays,
                companionPresenceEnabled = incoming.companionPresenceEnabled || existing.companionPresenceEnabled,
                timeZoneId = incoming.timeZoneId ?: existing.timeZoneId,
                offsetSeconds = if (incoming.offsetSeconds == 0) existing.offsetSeconds else incoming.offsetSeconds,
                driftHistory = incoming.driftHistory.ifEmpty { existing.driftHistory }.takeLast(MAX_DRIFT_SAMPLES),
            )
        }

        internal fun applySyncResult(
            watches: List<SavedWatch>,
            address: String,
            timestampIso: String,
            driftSample: WatchDriftSample? = null,
        ): List<SavedWatch> = watches.map { watch ->
            if (watch.address.equals(address, ignoreCase = true)) {
                watch.copy(
                    lastSyncedIso = timestampIso,
                    driftHistory = if (driftSample != null) {
                        (watch.driftHistory + driftSample).takeLast(MAX_DRIFT_SAMPLES)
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
                watch.copy(timeZoneId = timeZoneId, offsetSeconds = offsetSeconds)
            } else {
                watch
            }
        }

        internal fun appendDriftSample(
            watches: List<SavedWatch>,
            address: String,
            sample: WatchDriftSample,
        ): List<SavedWatch> = watches.map { watch ->
            if (watch.address.equals(address, ignoreCase = true)) {
                watch.copy(driftHistory = (watch.driftHistory + sample).takeLast(MAX_DRIFT_SAMPLES))
            } else {
                watch
            }
        }

        internal fun decodeWatchRecord(fields: Map<String, Any?>): SavedWatch? {
            val address = (fields["address"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            val name = (fields["name"] as? String)?.takeIf { it.isNotBlank() } ?: "(unnamed)"
            val driverId = (fields["driverId"] as? String)?.takeIf { it.isNotBlank() }
            val lastSyncedIso = (fields["lastSyncedIso"] as? String)?.takeIf { it.isNotBlank() }
            val stalenessReminderDays = (fields["stalenessReminderDays"] as? Number)?.toInt()
                ?.takeIf { it > 0 }
            val companionPresenceEnabled = fields["companionPresenceEnabled"] as? Boolean ?: false
            val timeZoneId = (fields["timeZoneId"] as? String)?.takeIf { it.isNotBlank() }
            val offsetSeconds = (fields["offsetSeconds"] as? Number)?.toInt() ?: 0
            val rawHistory = fields["driftHistory"] as? List<*>
            val driftHistory = rawHistory?.mapNotNull { entry ->
                val sampleMap = entry as? Map<*, *> ?: return@mapNotNull null
                val timestampIso = (sampleMap["timestampIso"] as? String)?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val driftSeconds = (sampleMap["driftSeconds"] as? Number)?.toDouble()
                    ?.takeIf { it.isFinite() }
                    ?: return@mapNotNull null
                val elapsed = (sampleMap["elapsedSinceLastSyncSeconds"] as? Number)?.toLong()
                    ?.takeIf { it > 0L }
                WatchDriftSample(
                    timestampIso = timestampIso,
                    driftSeconds = driftSeconds,
                    elapsedSinceLastSyncSeconds = elapsed,
                )
            }?.takeLast(MAX_DRIFT_SAMPLES).orEmpty()
            return SavedWatch(
                address = address,
                name = name,
                driverId = driverId,
                lastSyncedIso = lastSyncedIso,
                stalenessReminderDays = stalenessReminderDays,
                companionPresenceEnabled = companionPresenceEnabled,
                timeZoneId = timeZoneId,
                offsetSeconds = offsetSeconds,
                driftHistory = driftHistory,
            )
        }

        internal fun encodeWatchRecord(watch: SavedWatch): Map<String, Any> = buildMap {
            put("address", watch.address)
            put("name", watch.name)
            put("driverId", watch.driverId.orEmpty())
            put("lastSyncedIso", watch.lastSyncedIso.orEmpty())
            watch.stalenessReminderDays?.takeIf { it > 0 }?.let {
                put("stalenessReminderDays", it)
            }
            put("companionPresenceEnabled", watch.companionPresenceEnabled)
            put("timeZoneId", watch.timeZoneId.orEmpty())
            put("offsetSeconds", watch.offsetSeconds)
            put(
                "driftHistory",
                watch.driftHistory.takeLast(MAX_DRIFT_SAMPLES).map { sample ->
                    buildMap<String, Any> {
                        put("timestampIso", sample.timestampIso)
                        put("driftSeconds", sample.driftSeconds)
                        sample.elapsedSinceLastSyncSeconds?.takeIf { it > 0L }?.let {
                            put("elapsedSinceLastSyncSeconds", it)
                        }
                    }
                },
            )
        }

        internal fun parseWatches(raw: String): List<SavedWatch> = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val parsed = runCatching {
                        val obj = arr.getJSONObject(i)
                        val historyList = obj.optJSONArray("driftHistory")?.let { history ->
                            buildList {
                                for (index in 0 until history.length()) {
                                    val sample = history.optJSONObject(index) ?: continue
                                    add(
                                        buildMap<String, Any?> {
                                            put("timestampIso", sample.optString("timestampIso"))
                                            put("driftSeconds", sample.optDouble("driftSeconds", Double.NaN))
                                            if (sample.has("elapsedSinceLastSyncSeconds")) {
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
                        decodeWatchRecord(
                            mapOf(
                                "address" to obj.getString("address"),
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
                                "timeZoneId" to obj.optString("timeZoneId"),
                                "offsetSeconds" to obj.optInt("offsetSeconds", 0),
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
