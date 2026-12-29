package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleManager
import io.github.lilbordyyy.watchtimesync.ble.SyncStage
import io.github.lilbordyyy.watchtimesync.driver.SmFitDom3Driver
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class Dom3SessionFlowTest {
    private val driver = SmFitDom3Driver()
    private val fixedNow = ZonedDateTime.of(2026, 12, 25, 22, 0, 0, 0, ZoneOffset.ofHours(6))

    private fun ackFrame(cmd: Int, key: Int, payload: ByteArray = ByteArray(0)) =
        SmFitDom3Driver.SmaFrame(
            headerFlags = 0x11,
            cmd = cmd,
            key = key,
            flag = 0x00,
            payload = payload,
            isNack = false,
            isReply = true,
        )

    private fun nackFrame(cmd: Int, key: Int) =
        SmFitDom3Driver.SmaFrame(
            headerFlags = 0x31,
            cmd = cmd,
            key = key,
            flag = 0x00,
            payload = ByteArray(0),
            isNack = true,
            isReply = true,
        )

    @Test
    fun disconnectDuringSessionRethrowsWithoutClearingCachedSession() = runTest {
        var cleared = false
        var saved: Int? = null
        val calls = mutableListOf<Pair<Int, Int>>()
        val stages = mutableListOf<SyncStage>()

        val error = runCatching {
            BleManager.runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = 42,
                nowProvider = { fixedNow },
                randomIdProvider = { 99 },
                clearCachedSession = { cleared = true },
                saveCachedSession = { saved = it },
                onStage = { stages += it },
                writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                    calls += expectedCmd to expectedKey
                    throw IllegalStateException("Disconnected (status=0)")
                },
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertFalse(cleared)
        assertEquals(null, saved)
        assertTrue(stages.isEmpty())
        assertEquals(listOf(SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_SESSION_INT), calls)
    }

    @Test
    fun sessionTimeoutClearsCacheAndFallsBackToIdentity() = runTest {
        var cleared = false
        var saved: Int? = null
        val calls = mutableListOf<Pair<Int, Int>>()
        val stages = mutableListOf<SyncStage>()

        val result = BleManager.runDom3HandshakeAndSync(
            driver = driver,
            cachedSessionId = 42,
            nowProvider = { fixedNow },
            randomIdProvider = { 99 },
            clearCachedSession = { cleared = true },
            saveCachedSession = { saved = it },
            onStage = { stages += it },
            writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                calls += expectedCmd to expectedKey
                when (expectedCmd to expectedKey) {
                    SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_SESSION_INT -> null
                    SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_IDENTITY_INT ->
                        ackFrame(expectedCmd, expectedKey, byteArrayOf(0x00, 0x00, 0x00, 0x7B))
                    else -> ackFrame(expectedCmd, expectedKey)
                }
            },
        )

        assertTrue(cleared)
        assertEquals(0x7B, saved)
        assertEquals(
            listOf(SyncStage.CONFIRM_PAIRING, SyncStage.WRITING_TIME),
            stages,
        )
        assertEquals(fixedNow, result)
        assertEquals(
            listOf(
                SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_SESSION_INT,
                SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_IDENTITY_INT,
                SmFitDom3Driver.CMD_SET_INT to SmFitDom3Driver.KEY_TIME_ZONE_INT,
                SmFitDom3Driver.CMD_SET_INT to SmFitDom3Driver.KEY_TIME_INT,
            ),
            calls,
        )
    }

    @Test
    fun sessionNackClearsCacheAndFallsBackToIdentity() = runTest {
        var cleared = false
        var saved: Int? = null
        val stages = mutableListOf<SyncStage>()

        BleManager.runDom3HandshakeAndSync(
            driver = driver,
            cachedSessionId = 42,
            nowProvider = { fixedNow },
            randomIdProvider = { 77 },
            clearCachedSession = { cleared = true },
            saveCachedSession = { saved = it },
            onStage = { stages += it },
            writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                when (expectedCmd to expectedKey) {
                    SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_SESSION_INT ->
                        nackFrame(expectedCmd, expectedKey)
                    else -> ackFrame(expectedCmd, expectedKey)
                }
            },
        )

        assertTrue(cleared)
        assertEquals(77, saved)
        assertEquals(listOf(SyncStage.CONFIRM_PAIRING, SyncStage.WRITING_TIME), stages)
    }

    @Test
    fun firstBindIdentitySuccessEmitsConfirmPairingThenWritingTime() = runTest {
        var saved: Int? = null
        val stages = mutableListOf<SyncStage>()

        val result = BleManager.runDom3HandshakeAndSync(
            driver = driver,
            cachedSessionId = null,
            nowProvider = { fixedNow },
            randomIdProvider = { 88 },
            clearCachedSession = {},
            saveCachedSession = { saved = it },
            onStage = { stages += it },
            writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                ackFrame(expectedCmd, expectedKey)
            },
        )

        assertEquals(88, saved)
        assertEquals(fixedNow, result)
        assertEquals(listOf(SyncStage.CONFIRM_PAIRING, SyncStage.WRITING_TIME), stages)
    }

    @Test
    fun cachedSessionAckSkipsIdentity() = runTest {
        var cleared = false
        var saved: Int? = null
        val calls = mutableListOf<Pair<Int, Int>>()
        val stages = mutableListOf<SyncStage>()

        val result = BleManager.runDom3HandshakeAndSync(
            driver = driver,
            cachedSessionId = 42,
            nowProvider = { fixedNow },
            randomIdProvider = { 99 },
            clearCachedSession = { cleared = true },
            saveCachedSession = { saved = it },
            onStage = { stages += it },
            writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                calls += expectedCmd to expectedKey
                ackFrame(expectedCmd, expectedKey)
            },
        )

        assertFalse(cleared)
        assertEquals(null, saved)
        assertEquals(listOf(SyncStage.WRITING_TIME), stages)
        assertEquals(fixedNow, result)
        assertEquals(
            listOf(
                SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_SESSION_INT,
                SmFitDom3Driver.CMD_SET_INT to SmFitDom3Driver.KEY_TIME_ZONE_INT,
                SmFitDom3Driver.CMD_SET_INT to SmFitDom3Driver.KEY_TIME_INT,
            ),
            calls,
        )
    }

    @Test
    fun identityTimeoutAndNackThrowWithoutSavingCache() = runTest {
        var saved: Int? = null
        val stages = mutableListOf<SyncStage>()
        val timeoutError = runCatching {
            BleManager.runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = null,
                nowProvider = { fixedNow },
                randomIdProvider = { 55 },
                clearCachedSession = {},
                saveCachedSession = { saved = it },
                onStage = { stages += it },
                writeAndAwait = { _, _, _, _ -> null },
            )
        }.exceptionOrNull()
        assertTrue(timeoutError is IllegalStateException)
        assertEquals(null, saved)
        assertEquals(listOf(SyncStage.CONFIRM_PAIRING), stages)

        val nackError = runCatching {
            BleManager.runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = null,
                nowProvider = { fixedNow },
                randomIdProvider = { 55 },
                clearCachedSession = {},
                saveCachedSession = { saved = it },
                writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                    nackFrame(expectedCmd, expectedKey)
                },
            )
        }.exceptionOrNull()
        assertTrue(nackError is IllegalStateException)
        assertEquals(null, saved)
    }

    @Test
    fun timeZoneTimeoutMessageMentionsTimeZone() = runTest {
        val error = runCatching {
            BleManager.runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = 42,
                nowProvider = { fixedNow },
                randomIdProvider = { 99 },
                clearCachedSession = {},
                saveCachedSession = {},
                writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                    if (expectedCmd == SmFitDom3Driver.CMD_SET_INT && expectedKey == SmFitDom3Driver.KEY_TIME_ZONE_INT) {
                        null
                    } else {
                        ackFrame(expectedCmd, expectedKey)
                    }
                },
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertTrue(error?.message?.contains("time zone", ignoreCase = true) == true)
    }

    @Test
    fun timeZoneAndTimeNackThrowWithoutContinuing() = runTest {
        val tzCalls = mutableListOf<Pair<Int, Int>>()
        val tzError = runCatching {
            BleManager.runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = 42,
                nowProvider = { fixedNow },
                randomIdProvider = { 99 },
                clearCachedSession = {},
                saveCachedSession = {},
                writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                    tzCalls += expectedCmd to expectedKey
                    if (expectedCmd == SmFitDom3Driver.CMD_SET_INT && expectedKey == SmFitDom3Driver.KEY_TIME_ZONE_INT) {
                        nackFrame(expectedCmd, expectedKey)
                    } else {
                        ackFrame(expectedCmd, expectedKey)
                    }
                },
            )
        }.exceptionOrNull()
        assertTrue(tzError is IllegalStateException)
        assertEquals(
            listOf(
                SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_SESSION_INT,
                SmFitDom3Driver.CMD_SET_INT to SmFitDom3Driver.KEY_TIME_ZONE_INT,
            ),
            tzCalls,
        )

        val timeError = runCatching {
            BleManager.runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = 42,
                nowProvider = { fixedNow },
                randomIdProvider = { 99 },
                clearCachedSession = {},
                saveCachedSession = {},
                writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                    if (expectedCmd == SmFitDom3Driver.CMD_SET_INT && expectedKey == SmFitDom3Driver.KEY_TIME_INT) {
                        nackFrame(expectedCmd, expectedKey)
                    } else {
                        ackFrame(expectedCmd, expectedKey)
                    }
                },
            )
        }.exceptionOrNull()
        assertTrue(timeError is IllegalStateException)
    }

    @Test
    fun alignsTimeWriteToSecondBoundaryWithoutRealSleep() = runTest {
        var currentNow = fixedNow.withNano(750_000_000)
        val waited = mutableListOf<java.time.Duration>()
        val writtenTimePayloads = mutableListOf<ByteArray>()

        val syncedAt = BleManager.runDom3HandshakeAndSync(
            driver = driver,
            cachedSessionId = 42,
            nowProvider = { currentNow },
            randomIdProvider = { 99 },
            clearCachedSession = {},
            saveCachedSession = {},
            sleeper = { duration ->
                waited += duration
                currentNow = currentNow.plus(duration)
            },
            writeAndAwait = { cmd, expectedCmd, expectedKey, _ ->
                if (expectedCmd == SmFitDom3Driver.CMD_SET_INT && expectedKey == SmFitDom3Driver.KEY_TIME_INT) {
                    writtenTimePayloads += cmd.payload
                }
                ackFrame(expectedCmd, expectedKey)
            },
        )

        assertEquals(listOf(java.time.Duration.ofMillis(250)), waited)
        val expectedNextSecond = fixedNow.plusSeconds(1)
        assertEquals(expectedNextSecond, syncedAt)
        assertEquals(
            driver.encodeTimePayload(expectedNextSecond).toList(),
            writtenTimePayloads.single().toList(),
        )
    }
}
