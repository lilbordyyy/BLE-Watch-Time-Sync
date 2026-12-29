package io.github.lilbordyyy.watchtimesync

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class TimeSyncPolicyTest {
    @Test
    fun validatesSystemIanaAndFixedOffsetZones() {
        assertEquals(ZoneId.of("UTC"), validateTimeZoneId("UTC"))
        assertEquals(ZoneOffset.UTC, validateTimeZoneId("UTC").normalized())
        assertEquals(ZoneOffset.ofHoursMinutes(5, 30), validateTimeZoneId("+05:30"))
        assertEquals("Asia/Tokyo", validateTimeZoneId("Asia/Tokyo").id)
        assertTrue(runCatching { validateTimeZoneId("Not/AZone") }.isFailure)
    }

    @Test
    fun appliesTimezoneAndOffsetWithoutChangingTheInstantFirst() {
        val source = ZonedDateTime.parse("2026-05-13T08:30:45Z")
        val result = applyTimePolicy(source, "+06:00", 90)
        assertEquals("2026-05-13T14:32:15+06:00", result.toString())
        assertEquals(source.toInstant().plusSeconds(90), result.toInstant())
    }

    @Test
    fun parsesAndFormatsOffsetsAndDrift() {
        assertEquals(0, parseOffsetSecondsInput(""))
        assertEquals(300, parseOffsetSecondsInput("+5m"))
        assertEquals(-600, parseOffsetSecondsInput("-10m"))
        assertEquals(90, parseOffsetSecondsInput("+90s"))
        assertEquals(-45, parseOffsetSecondsInput("-45"))
        assertEquals(3_600, parseOffsetSecondsInput("60m"))
        assertNull(parseOffsetSecondsInput("61m"))
        assertNull(parseOffsetSecondsInput("3601s"))
        assertNull(parseOffsetSecondsInput("abc"))

        assertEquals("0s", formatOffsetInput(0))
        assertEquals("+5m", formatOffsetInput(300))
        assertEquals("-10m", formatOffsetInput(-600))
        assertEquals("+90s", formatOffsetInput(90))

        assertEquals("Time zone: System; offset: 0s", formatTimePolicySummary(null, 0))
        assertEquals("Time zone: Asia/Tokyo; offset: +5m", formatTimePolicySummary("Asia/Tokyo", 300))
        assertEquals("+4.2s fast", formatDrift(4.2))
        assertEquals("-12.8s slow", formatDrift(-12.8))
        assertEquals("0.0s", formatDrift(0.01))
    }

    @Test
    fun estimatesPostSyncDriftRatePerDayOnlyAfterMinimumInterval() {
        // Single sample with explicit elapsed interval since last sync (2 days, +4.0s -> +2.0 s/day).
        val singleWithElapsed = WatchDriftSample(
            timestampIso = "2026-01-03T00:00:00Z",
            driftSeconds = 4.0,
            elapsedSinceLastSyncSeconds = 172_800L,
        )
        assertEquals(2.0, estimateDriftRateSecondsPerDay(listOf(singleWithElapsed))!!, 0.001)

        // Repeated syncs reset the clock each time; consistent +4.0s every 2 days must still estimate +2.0 s/day.
        val day2 = WatchDriftSample("2026-01-03T00:00:00Z", 4.0, elapsedSinceLastSyncSeconds = 172_800L)
        val day4 = WatchDriftSample("2026-01-05T00:00:00Z", 4.0, elapsedSinceLastSyncSeconds = 172_800L)
        assertEquals(2.0, estimateDriftRateSecondsPerDay(listOf(day2, day4))!!, 0.001)

        // Legacy samples without explicit elapsed fall back to interval from prior sync sample.
        val first = WatchDriftSample("2026-01-01T00:00:00Z", 1.0)
        val tooSoon = WatchDriftSample("2026-01-01T00:59:59Z", 2.0)
        val later = WatchDriftSample("2026-01-01T02:00:00Z", 2.0)
        assertNull(estimateDriftRateSecondsPerDay(listOf(first, tooSoon)))
        assertEquals(24.0, estimateDriftRateSecondsPerDay(listOf(first, later))!!, 0.001)
        assertNull(estimateDriftRateSecondsPerDay(listOf(first, first.copy(timestampIso = "bad"))))
    }

    @Test
    fun plansAndAlignsWithoutRealSleepIncludingEarlyTimerWakeup() = runTest {
        var now = Instant.parse("2026-01-01T00:00:00.750Z")
        assertEquals(Duration.ofMillis(250), planSecondBoundary(now))
        var waited: Duration? = null
        val aligned = alignToSecondBoundary(
            nowProvider = { now },
            sleeper = { duration ->
                waited = duration
                now = now.plus(duration)
            },
        )
        assertEquals(Duration.ofMillis(250), waited)
        assertEquals(Instant.parse("2026-01-01T00:00:01Z"), aligned)
        assertEquals(Duration.ZERO, planSecondBoundary(aligned))

        // Early timer wakeup (1 ms before boundary) must still encode ceil(now), not regress.
        val earlyStart = Instant.parse("2026-01-01T00:00:00.600Z")
        var earlyNow = earlyStart
        val earlyAligned = alignToSecondBoundary(
            nowProvider = { earlyNow },
            sleeper = { earlyNow = Instant.parse("2026-01-01T00:00:00.999Z") },
        )
        assertEquals(Instant.parse("2026-01-01T00:00:01Z"), earlyAligned)
    }
}
