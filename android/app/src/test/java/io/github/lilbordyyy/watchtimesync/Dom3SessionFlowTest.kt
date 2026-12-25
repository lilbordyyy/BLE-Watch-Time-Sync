package io.github.lilbordyyy.watchtimesync

import io.github.lilbordyyy.watchtimesync.ble.BleManager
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

        val error = runCatching {
            BleManager.runDom3HandshakeAndSync(
                driver = driver,
                cachedSessionId = 42,
                nowProvider = { fixedNow },
                randomIdProvider = { 99 },
                clearCachedSession = { cleared = true },
                saveCachedSession = { saved = it },
                writeAndAwait = { _, expectedCmd, expectedKey, _ ->
                    calls += expectedCmd to expectedKey
                    throw IllegalStateException("Disconnected (status=0)")
                },
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertFalse(cleared)
        assertEquals(null, saved)
        assertEquals(listOf(SmFitDom3Driver.CMD_SESSION_INT to SmFitDom3Driver.KEY_SESSION_INT), calls)
    }

    @Test
    fun sessionTimeoutClearsCacheAndFallsBackToIdentity() = runTest {
        var cleared = false
        var saved: Int? = null
        val calls = mutableListOf<Pair<Int, Int>>()

        val result = BleManager.runDom3HandshakeAndSync(
            driver = driver,
            cachedSessionId = 42,
            nowProvider = { fixedNow },
            randomIdProvider = { 99 },
            clearCachedSession = { cleared = true },
            saveCachedSession = { saved = it },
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

        BleManager.runDom3HandshakeAndSync(
            driver = driver,
            cachedSessionId = 42,
            nowProvider = { fixedNow },
            randomIdProvider = { 77 },
            clearCachedSession = { cleared = true },
            saveCachedSession = { saved = it },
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
    }
}
