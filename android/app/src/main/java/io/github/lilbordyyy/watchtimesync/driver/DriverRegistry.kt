package io.github.lilbordyyy.watchtimesync.driver

import java.util.UUID

object DriverRegistry {
    private val drivers: List<WatchDriver> = listOf(
        StandardCtsDriver(),
        KospetT2Driver(),
        FitCloudDom3Driver(),
    )

    fun all(): List<WatchDriver> = drivers

    fun findById(id: String): WatchDriver? = drivers.firstOrNull { it.id == id }

    fun bestMatch(name: String?, advertisedUuids: List<UUID>): WatchDriver? {
        return drivers
            .map { driver -> driver to driver.matchScore(name, advertisedUuids) }
            .filter { (_, score) -> score > 0 }
            .maxByOrNull { (_, score) -> score }
            ?.first
    }
}
