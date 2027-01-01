package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.SavedWatch
import io.github.lilbordyyy.watchtimesync.driver.WatchDriver
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

data class WatchDriftSample(
    val timestampIso: String,
    val driftSeconds: Double,
    val elapsedSinceLastSyncSeconds: Long? = null,
)

data class SyncWithPolicyResult(
    val actualSyncedAt: ZonedDateTime,
    val targetTime: ZonedDateTime,
    val timestampIso: String,
    val driftSample: WatchDriftSample? = null,
)

suspend fun syncWatchWithPolicy(
    watch: SavedWatch,
    driver: WatchDriver,
    nowProvider: () -> ZonedDateTime = { ZonedDateTime.now() },
    runSync: suspend (
        address: String,
        driver: WatchDriver,
        nowProvider: () -> ZonedDateTime,
        timeZoneId: String?,
        offsetSeconds: Int,
        onDriftSample: (Double) -> Unit,
    ) -> ZonedDateTime,
    persistSync: suspend (
        address: String,
        timestampIso: String,
        driftSample: WatchDriftSample?,
    ) -> Unit,
): SyncWithPolicyResult {
    var preSyncDrift: Double? = null
    val previousSyncInstant = parseIsoInstantOrNull(watch.lastSyncedIso)
    val actualSyncedAt = runSync(
        watch.address,
        driver,
        nowProvider,
        watch.timeZoneId,
        watch.offsetSeconds,
    ) { drift -> preSyncDrift = drift }
    val timestampIso = actualSyncedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    val driftSample = if (watch.skipNextDriftSample) {
        null
    } else {
        preSyncDrift?.let { drift ->
            val elapsed = previousSyncInstant?.let {
                Duration.between(it, actualSyncedAt.toInstant()).seconds
            }?.takeIf { it > 0L }
            WatchDriftSample(
                timestampIso = timestampIso,
                driftSeconds = drift,
                elapsedSinceLastSyncSeconds = elapsed,
            )
        }
    }
    persistSync(watch.address, timestampIso, driftSample)
    return SyncWithPolicyResult(
        actualSyncedAt = actualSyncedAt,
        targetTime = applyTimePolicy(actualSyncedAt, watch.timeZoneId, watch.offsetSeconds),
        timestampIso = timestampIso,
        driftSample = driftSample,
    )
}

fun validateTimeZoneId(timeZoneId: String?): ZoneId {
    val value = timeZoneId?.trim().orEmpty()
    return if (value.isBlank() || value.equals("system", ignoreCase = true)) {
        ZoneId.systemDefault()
    } else {
        ZoneId.of(value)
    }
}

fun applyTimePolicy(
    now: ZonedDateTime,
    timeZoneId: String?,
    offsetSeconds: Int,
): ZonedDateTime = now.withZoneSameInstant(validateTimeZoneId(timeZoneId)).plusSeconds(offsetSeconds.toLong())

fun parseOffsetSecondsInput(raw: String): Int? {
    val trimmed = raw.trim().lowercase(Locale.ROOT)
    if (trimmed.isEmpty()) return 0
    val multiplier = when {
        trimmed.endsWith("m") -> 60
        trimmed.endsWith("s") -> 1
        else -> 1
    }
    val numeric = if (trimmed.endsWith("m") || trimmed.endsWith("s")) {
        trimmed.dropLast(1).trim()
    } else {
        trimmed
    }
    val value = numeric.toIntOrNull() ?: return null
    val seconds = value.toLong() * multiplier.toLong()
    return if (seconds in MIN_OFFSET_SECONDS.toLong()..MAX_OFFSET_SECONDS.toLong()) {
        seconds.toInt()
    } else {
        null
    }
}

fun formatOffsetInput(offsetSeconds: Int): String = when {
    offsetSeconds == 0 -> "0s"
    offsetSeconds % 60 == 0 -> "${if (offsetSeconds > 0) "+" else ""}${offsetSeconds / 60}m"
    else -> "${if (offsetSeconds > 0) "+" else ""}${offsetSeconds}s"
}

fun formatTimePolicySummary(timeZoneId: String?, offsetSeconds: Int): String {
    val zone = timeZoneId?.takeIf { it.isNotBlank() } ?: "System"
    return "Time zone: $zone; offset: ${formatOffsetInput(offsetSeconds)}"
}

fun formatDrift(seconds: Double): String {
    require(seconds.isFinite()) { "Drift must be finite" }
    if (abs(seconds) < 0.05) return "0.0s"
    return "${formatSignedSeconds(seconds)} ${if (seconds > 0) "fast" else "slow"}"
}

fun parseIsoInstantOrNull(iso: String?): Instant? {
    if (iso.isNullOrBlank()) return null
    return runCatching { OffsetDateTime.parse(iso).toInstant() }
        .recoverCatching { Instant.parse(iso) }
        .getOrNull()
}

/**
 * Estimates clock drift rate in seconds per day from pre-sync drift samples.
 * Because each sync resets the watch clock error to ~0, each sample represents
 * drift accumulated since the prior sync (either explicit [WatchDriftSample.elapsedSinceLastSyncSeconds]
 * or the elapsed time since the previous recorded sync sample).
 */
fun estimateDriftRateSecondsPerDay(samples: List<WatchDriftSample>): Double? {
    val ordered = samples.mapNotNull { sample ->
        val instant = parseIsoInstantOrNull(sample.timestampIso) ?: return@mapNotNull null
        if (!sample.driftSeconds.isFinite()) return@mapNotNull null
        instant to sample
    }.sortedBy { it.first }
    if (ordered.isEmpty()) return null

    var totalDriftSeconds = 0.0
    var totalElapsedSeconds = 0.0
    for (index in ordered.indices) {
        val (instant, sample) = ordered[index]
        val elapsedSeconds = sample.elapsedSinceLastSyncSeconds?.takeIf { it > 0L }
            ?: if (index > 0) {
                Duration.between(ordered[index - 1].first, instant).seconds
            } else {
                null
            }
        if (elapsedSeconds != null && elapsedSeconds >= MIN_DRIFT_SAMPLE_INTERVAL_SECONDS) {
            totalDriftSeconds += sample.driftSeconds
            totalElapsedSeconds += elapsedSeconds.toDouble()
        }
    }
    if (totalElapsedSeconds < MIN_DRIFT_SAMPLE_INTERVAL_SECONDS) return null
    return totalDriftSeconds * SECONDS_PER_DAY / totalElapsedSeconds
}

fun planSecondBoundary(now: Instant): Duration {
    val elapsedNanos = now.nano.toLong()
    val remainingNanos = if (elapsedNanos == 0L) 0L else NANOS_PER_SECOND - elapsedNanos
    return Duration.ofNanos(remainingNanos)
}

suspend fun alignToSecondBoundary(
    nowProvider: () -> Instant = Instant::now,
    sleeper: suspend (Duration) -> Unit = { duration ->
        val millis = (duration.toNanos() + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI
        delay(if (duration.isZero) 0L else millis.coerceAtLeast(1L))
    },
): Instant {
    val initial = nowProvider()
    val wait = planSecondBoundary(initial)
    if (wait.isZero) return initial
    val target = initial.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)
    sleeper(wait)
    val after = nowProvider().truncatedTo(ChronoUnit.SECONDS)
    return if (after.isAfter(target)) after else target
}

private fun formatSignedSeconds(seconds: Double): String {
    val sign = if (seconds > 0) "+" else if (seconds < 0) "-" else ""
    return "$sign${"%.1f".format(Locale.ROOT, abs(seconds))}s"
}

const val MIN_OFFSET_SECONDS = -3_600
const val MAX_OFFSET_SECONDS = 3_600
private const val NANOS_PER_SECOND = 1_000_000_000L
private const val NANOS_PER_MILLI = 1_000_000L
private const val SECONDS_PER_DAY = 86_400.0
private const val MIN_DRIFT_SAMPLE_INTERVAL_SECONDS = 3_600L
