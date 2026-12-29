package io.github.lilbordyyy.watchtimesync.data

import io.github.lilbordyyy.watchtimesync.ble.SavedWatch

fun decodeWatchRecord(record: Map<String, Any?>): SavedWatch? {
    val address = record["address"] as? String ?: return null
    if (address.isBlank()) return null
    return SavedWatch(
        address = address,
        name = (record["name"] as? String)?.ifBlank { "(unnamed)" } ?: "(unnamed)",
        driverId = (record["driverId"] as? String)?.ifBlank { null },
        lastSyncedIso = (record["lastSyncedIso"] as? String)?.ifBlank { null },
        stalenessReminderDays = (record["stalenessReminderDays"] as? Number)?.toInt()
            ?.takeIf { it > 0 },
        companionPresenceEnabled = record["companionPresenceEnabled"] as? Boolean ?: false,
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
