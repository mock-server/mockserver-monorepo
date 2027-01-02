package com.mockserver.jetbrains

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The breakpoint debugger reports one outage once and one recovery once, however often the socket reports them. */
class BreakpointConnectionStatusTest {

    @Test
    fun `a failed open is one notice, in the wording that names the port`() {
        val status = BreakpointConnectionStatus(1080)
        assertEquals("Connecting to localhost:1080…", status.connecting())
        assertEquals(
            "Disconnected — could not open the breakpoint WebSocket on localhost:1080. Is MockServer running there? (Connection refused)",
            status.disconnected("Connection refused")
        )
        // the same failure again (an error, then a close) says nothing new
        assertNull(status.disconnected(null))
        assertNull(status.disconnected("Connection refused"))
    }

    @Test
    fun `a dropped connection is one notice, a recovery one, and a second outage one again`() {
        val status = BreakpointConnectionStatus(1080)
        status.connecting()
        assertEquals("Connected (clientId abcd1234)", status.connected("abcd1234"))
        assertNull(status.connected("abcd1234"))

        assertEquals("Disconnected — closed \\u202e", status.disconnected("closed \u202e"))
        assertNull(status.disconnected("send failed"))

        status.connecting()
        assertEquals("Connected (clientId abcd1234)", status.connected("abcd1234"))
        assertEquals("Disconnected", status.disconnected(""))
        assertNull(status.disconnected(null))
    }

    @Test
    fun `a disconnect the user asked for is not reported as an outage`() {
        val status = BreakpointConnectionStatus(1080)
        status.connecting()
        status.connected("x")
        assertEquals("Disconnected", status.closedByUser())
        assertNull(status.disconnected(null))
    }
}
