package io.github.lilbordyyy.watchtimesync.driver

import java.util.UUID

object DriverRegistry {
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
}
