package com.infobip.uisdk.internal

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveConnectionTokenGuardTest {

    private var connected = false
    private var disconnectCount = 0

    private fun TestScope.guard(disconnectWorks: Boolean = true) = ActiveConnectionTokenGuard(
        isConnected = { connected },
        disconnect = {
            disconnectCount++
            if (disconnectWorks) connected = false
        },
        nowMs = { currentTime },
    )

    @Test
    fun `closes a connection opened with a previous token`() = runTest {
        val guard = guard()
        guard.onConnecting("receive-only")
        connected = true

        assertTrue(guard.closeIfStale("can-call"))

        assertFalse(connected)
        assertEquals(1, disconnectCount)
    }

    @Test
    fun `keeps a connection opened with the same token`() = runTest {
        val guard = guard()
        guard.onConnecting("can-call")
        connected = true

        assertFalse(guard.closeIfStale("can-call"))

        assertTrue(connected)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `closes a connection whose token is unknown`() = runTest {
        connected = true

        assertTrue(guard().closeIfStale("can-call"))

        assertFalse(connected)
    }

    @Test
    fun `does not delay the first call without a connection`() = runTest {
        assertFalse(guard().closeIfStale("can-call"))

        assertEquals(0, disconnectCount)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `waits for a connection still opening with a previous token and closes it`() = runTest {
        val guard = guard()
        guard.onConnecting("receive-only")
        launch {
            delay(1_000)
            connected = true
        }

        assertTrue(guard.closeIfStale("can-call"))

        assertFalse(connected)
        assertEquals(1, disconnectCount)
    }

    @Test
    fun `does not wait for a connection that dropped long ago`() = runTest {
        val guard = guard()
        guard.onConnecting("receive-only")
        delay(60_000)

        assertFalse(guard.closeIfStale("can-call"))

        assertEquals(60_000L, currentTime)
    }

    @Test
    fun `needs reopening after closing until a new connection is opened`() = runTest {
        val guard = guard()
        guard.onConnecting("receive-only")
        connected = true
        assertFalse(guard.needsReopen)

        guard.closeIfStale("can-call")
        assertTrue(guard.needsReopen)

        guard.onConnecting("can-call")
        assertFalse(guard.needsReopen)
    }

    @Test
    fun `needs reopening when cancelled after closing`() = runTest {
        val guard = guard()
        guard.onConnecting("receive-only")
        connected = true

        val job = launch { guard.closeIfStale("can-call") }
        delay(100)
        job.cancelAndJoin()

        assertFalse(connected)
        assertTrue(guard.needsReopen)
    }

    @Test
    fun `fails when the previous connection cannot be closed`() = runTest {
        val guard = guard(disconnectWorks = false)
        guard.onConnecting("receive-only")
        connected = true

        val result = runCatching { guard.closeIfStale("can-call") }

        assertTrue(result.exceptionOrNull() is IllegalStateException)
    }
}
