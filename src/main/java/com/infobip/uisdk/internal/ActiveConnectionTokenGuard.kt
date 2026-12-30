package com.infobip.uisdk.internal

import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * Tracks which token the Infobip WebSocket was opened with.
 *
 * Infobip RTC authenticates only the WebSocket handshake: while the socket is connected, the
 * token passed to `callWebrtc()` is ignored and the server applies the handshake token's
 * permissions. A socket opened with another token must therefore be closed before calling.
 */
internal class ActiveConnectionTokenGuard(
    private val isConnected: () -> Boolean,
    private val disconnect: () -> Unit,
    // Monotonic: a wall-clock change must not stretch the waits below.
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private class Connection(val token: String, val startedAtMs: Long)

    @Volatile
    private var connection: Connection? = null

    /** True after [closeIfStale] closed a socket and until a new one is opened. */
    @Volatile
    var needsReopen: Boolean = false
        private set

    /** Call when a socket is opened with [token]. */
    fun onConnecting(token: String) {
        needsReopen = false
        connection = Connection(token, nowMs())
    }

    /**
     * Closes the socket when it was not opened with [token], so Infobip RTC opens a new one.
     *
     * @return true when a stale socket was closed.
     * @throws IllegalStateException when the stale socket cannot be closed; calling anyway
     * would use the wrong token's permissions.
     */
    suspend fun closeIfStale(token: String): Boolean {
        val current = connection
        if (current?.token == token) return false

        if (!isConnected()) {
            // Infobip reports a socket that is still opening as offline and ignores
            // disconnect() for it, so let a recent attempt finish before closing it.
            val connectDeadline = (current ?: return false).startedAtMs + CONNECT_TIMEOUT_MS
            if (!pollUntil(connectDeadline) { isConnected() }) return false
        }

        needsReopen = true
        disconnect()
        check(pollUntil(nowMs() + DISCONNECT_TIMEOUT_MS) { !isConnected() }) {
            "Could not close the Infobip connection opened with a previous token."
        }
        delay(SETTLE_DELAY_MS)
        return true
    }

    private suspend fun pollUntil(deadlineMs: Long, condition: () -> Boolean): Boolean {
        while (!condition()) {
            if (nowMs() >= deadlineMs) return false
            delay(POLL_MS)
        }
        return true
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 3_000L
        const val DISCONNECT_TIMEOUT_MS = 2_000L
        const val SETTLE_DELAY_MS = 500L
        const val POLL_MS = 50L
    }
}
