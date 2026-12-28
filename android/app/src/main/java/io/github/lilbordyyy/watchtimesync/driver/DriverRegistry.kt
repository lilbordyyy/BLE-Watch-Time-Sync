package io.github.lilbordyyy.watchtimesync.driver

import io.github.lilbordyyy.watchtimesync.ble.GattInspectionReport
import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import java.util.UUID

object DriverRegistry {
    private const val UNNAMED_DEVICE = "(unnamed)"

    private val drivers: List<WatchDriver> = listOf(
        StandardCtsDriver(),
        KospetT2Driver(),
        SmFitDom3Driver(),
    )

    private val legacyAliases: Map<String, String> = mapOf(
        "fitcloud_dom3" to "sm_fit_dom3",
        "swiss_military_dom3" to "sm_fit_dom3",
    )

    fun all(): List<WatchDriver> = drivers

    fun findById(id: String): WatchDriver? {
        val canonicalId = legacyAliases[id] ?: id
        return drivers.firstOrNull { it.id == canonicalId }
    }

    fun bestMatch(name: String?, advertisedUuids: List<UUID>): WatchDriver? {
        return drivers
            .map { driver -> driver to driver.matchScore(name, advertisedUuids) }
            .filter { (_, score) -> score > 0 }
            .maxByOrNull { (_, score) -> score }
            ?.first
    }

    /**
     * Resolve a safe driver match from a completed GATT inspection report.
     * Matches Standard CTS only when 0x1805 exposes a writable 0x2A2B characteristic,
     * and falls back strictly to name-based matching (never generic GATT UUIDs).
     */
    fun matchFromInspection(report: GattInspectionReport): WatchDriver? {
        if (hasWritableCts(report)) {
            return findById("cts")
        }
        val resolvedName = report.deviceName.trim()
        if (resolvedName.isEmpty() || resolvedName == UNNAMED_DEVICE) {
            return null
        }
        return bestMatch(name = resolvedName, advertisedUuids = emptyList())
    }

    /**
     * Return an updated SavedWatch when inspection resolves a missing driver or a
     * non-placeholder device name, or null if no saved fields need updating.
     */
    fun resolveSavedWatchFromInspection(
        watch: SavedWatch,
        report: GattInspectionReport,
    ): SavedWatch? {
        val inspectedName = report.deviceName.trim()
        val resolvedName = if (
            (watch.name.isBlank() || watch.name == UNNAMED_DEVICE) &&
            inspectedName.isNotEmpty() &&
            inspectedName != UNNAMED_DEVICE
        ) {
            inspectedName
        } else {
            watch.name
        }

        val existingDriver = watch.driverId?.let { findById(it) }
        val resolvedDriverId = if (existingDriver == null) {
            matchFromInspection(report)?.id ?: watch.driverId
        } else {
            watch.driverId
        }

        val updated = watch.copy(
            name = resolvedName,
            driverId = resolvedDriverId,
        )
        return if (updated != watch) updated else null
    }

    private fun hasWritableCts(report: GattInspectionReport): Boolean {
        return report.services.any { service ->
            service.uuid == StandardCtsDriver.SERVICE_UUID &&
                service.characteristics.any { char ->
                    char.uuid == StandardCtsDriver.CHAR_UUID &&
                        char.properties.any { prop ->
                            prop.equals("write", ignoreCase = true) ||
                                prop.equals("write-no-resp", ignoreCase = true)
                        }
                }
        }
    }
}
