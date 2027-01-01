package io.github.lilbordyyy.watchtimesync.data

import io.github.lilbordyyy.watchtimesync.MAX_OFFSET_SECONDS
import io.github.lilbordyyy.watchtimesync.MIN_OFFSET_SECONDS
import io.github.lilbordyyy.watchtimesync.WatchDriftSample
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch

const val MAX_DRIFT_SAMPLES = 20

fun decodeWatchRecord(record: Map<String, Any?>): SavedWatch? {
    val address = (record["address"] as? String)?.takeIf { it.isNotBlank() } ?: return null
    val name = (record["name"] as? String)?.takeIf { it.isNotBlank() } ?: "(unnamed)"
    val driverId = (record["driverId"] as? String)?.takeIf { it.isNotBlank() }
    val lastSyncedIso = (record["lastSyncedIso"] as? String)?.takeIf { it.isNotBlank() }
    val stalenessReminderDays = (record["stalenessReminderDays"] as? Number)?.toInt()
        ?.takeIf { it > 0 }
    val companionPresenceEnabled = record["companionPresenceEnabled"] as? Boolean ?: false
    val timeZoneId = (record["timeZoneId"] as? String)?.takeIf { it.isNotBlank() }
    val offsetSeconds = ((record["offsetSeconds"] as? Number)?.toInt() ?: 0)
        .coerceIn(MIN_OFFSET_SECONDS, MAX_OFFSET_SECONDS)
    val skipNextDriftSample = record["skipNextDriftSample"] as? Boolean ?: false
    val rawHistory = record["driftHistory"] as? List<*>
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
        skipNextDriftSample = skipNextDriftSample,
    )
}

fun encodeWatchRecord(watch: SavedWatch): Map<String, Any> = buildMap {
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
    put("skipNextDriftSample", watch.skipNextDriftSample)
    put(
        "driftHistory",
        watch.driftHistory
            .filter { it.driftSeconds.isFinite() }
            .takeLast(MAX_DRIFT_SAMPLES)
            .map { sample ->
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

fun mergeWatch(existing: SavedWatch, incoming: SavedWatch): SavedWatch {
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
        skipNextDriftSample = incoming.skipNextDriftSample || existing.skipNextDriftSample,
    )
}

fun applyStalenessReminderUpdate(
    watches: List<SavedWatch>,
    address: String,
    days: Int?,
): List<SavedWatch> = watches.map { watch ->
    if (watch.address.equals(address, ignoreCase = true)) {
        watch.copy(stalenessReminderDays = days?.takeIf { it > 0 })
    } else {
        watch
    }
}

fun applyCompanionPresenceUpdate(
    watches: List<SavedWatch>,
    address: String,
    enabled: Boolean,
): List<SavedWatch> = watches.map { watch ->
    if (watch.address.equals(address, ignoreCase = true)) {
        watch.copy(companionPresenceEnabled = enabled)
    } else {
        watch
    }
}
