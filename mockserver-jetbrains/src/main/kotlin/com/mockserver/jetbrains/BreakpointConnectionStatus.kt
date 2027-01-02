package com.mockserver.jetbrains

/**
 * What the breakpoint debugger's status line says about its WebSocket: one notice per outage and one per recovery.
 *
 * A single failure reaches the tool window several times (a failed open, an error and then a close, a failed send),
 * so each method returns the new status text, or null when it would repeat the one already shown for this outage.
 * A failed open keeps the actionable wording the balloon used to repeat. Call on the EDT.
 */
class BreakpointConnectionStatus(private val port: Int) {

    private enum class State { IDLE, CONNECTING, CONNECTED, DOWN }

    private var state = State.IDLE

    /** The user asked to connect. */
    fun connecting(): String {
        state = State.CONNECTING
        return "Connecting to localhost:$port…"
    }

    /** The socket opened; null when it was already open. */
    fun connected(clientIdSuffix: String): String? {
        if (state == State.CONNECTED) return null
        state = State.CONNECTED
        return "Connected (clientId $clientIdSuffix)"
    }

    /** The socket could not open, or dropped, because of [cause]; null when this outage was already reported. */
    fun disconnected(cause: String?): String? {
        val wasConnecting = state == State.CONNECTING
        if (state == State.DOWN || state == State.IDLE) return null
        state = State.DOWN
        val detail = cause?.takeIf { it.isNotBlank() }?.let { ServerError.visibleText(it) }
        return if (wasConnecting) {
            "Disconnected — could not open the breakpoint WebSocket on localhost:$port. Is MockServer running there?" +
                (detail?.let { " ($it)" } ?: "")
        } else {
            if (detail != null) "Disconnected — $detail" else "Disconnected"
        }
    }

    /** The user disconnected; not an outage. */
    fun closedByUser(): String {
        state = State.IDLE
        return "Disconnected"
    }
}
