package com.mockserver.jetbrains

import org.junit.jupiter.api.Test
import java.io.File
import java.io.StringReader
import javax.swing.text.html.HTMLEditorKit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * IntelliJ renders notification content as HTML, and the plugin's notifications quote
 * text MockServer sent back. These tests render [MockServerNotifier.balloonContent]
 * through Swing's HTML kit (the same family of renderer a balloon uses) and check a
 * hostile body comes out as the literal text, not as markup.
 */
class MockServerNotifierTest {

    @Test
    fun `a server body with markup renders as literal text`() {
        val body = """MockServer returned 400: <a href="https://evil.example">click</a><img src=x onerror='alert(1)'> &amp; done"""

        val rendered = renderAsHtml(MockServerNotifier.balloonContent(body))

        assertEquals(body, rendered)
    }

    @Test
    fun `a long body is cut to the maximum and still escaped`() {
        val body = "<b>" + "x".repeat(MockServerNotifier.MAX_CONTENT_LENGTH * 2)

        val content = MockServerNotifier.balloonContent(body)

        assertTrue(!content.contains("<b>"), content.take(80))
        assertTrue(content.startsWith("&lt;b&gt;xxx"), content.take(80))
        assertTrue(content.endsWith("(truncated, more in idea.log)"), content.takeLast(80))
        assertTrue(content.length < MockServerNotifier.MAX_CONTENT_LENGTH + 100, "length ${content.length}")
    }

    @Test
    fun `cutting never splits a surrogate pair`() {
        val body = "a".repeat(MockServerNotifier.MAX_CONTENT_LENGTH - 1) + "😀" + "tail"

        val content = MockServerNotifier.balloonContent(body)

        assertTrue(content.startsWith("a".repeat(MockServerNotifier.MAX_CONTENT_LENGTH - 1) + "…"), "dangling high surrogate")
    }

    @Test
    fun `the text logged to idea log has credential headers masked and is capped`() {
        val body = "400: {\"headers\":{\"Authorization\":[\"Bearer s1\"],\"X-Api-Key\" : \"s2\",\"Accept\":[\"a\"]}," +
            "\"h\":[{\"name\":\"Cookie\",\"values\":[\"s3\"]}]}\nProxy-Authorization: Basic s4\nHost: h\n" +
            "x".repeat(MockServerNotifier.MAX_LOGGED_LENGTH * 4)

        val logged = MockServerNotifier.loggedText(body)

        for (secret in listOf("s1", "s2", "s3", "s4")) {
            assertTrue(!logged.contains(secret), "$secret leaked: ${logged.take(300)}")
        }
        assertTrue(logged.contains("\"Accept\":[\"a\"]") && logged.contains("Host: h"), logged.take(300))
        assertTrue(logged.length < MockServerNotifier.MAX_LOGGED_LENGTH + 100, "length ${logged.length}")
        assertTrue(logged.endsWith("more characters not logged)"), logged.takeLast(80))
    }

    @Test
    fun `credential values are masked in every form MockServer echoes them`() {
        val cases = mapOf(
            "{\"h\":[{\"values\":[\"a]b s5\"],\"name\":\"Set-Cookie\"},{\"name\":\"Accept\",\"values\":[\"ok\"]}]}" to "s5",
            "{\"message\":\"bad: {\\\"headers\\\":{\\\"Authorization\\\":[\\\"Bearer s6 \\\\\\\" more\\\"],\\\"Host\\\":[\\\"h\\\"]}}\"}" to "s6",
            "{\"m\":\"x {\\\"name\\\":\\\"Cookie\\\",\\\"values\\\":[\\\"s7\\\"]} y\"}" to "s7",
            "400 error: request had Authorization: Bearer s8 and more\nHost: h" to "s8",
            "{\"headers\":{\"authorization\":[\"a\",\"b s9\"],\"Accept\":[\"ok\"]}}" to "s9",
            "{\"Authorization\":\"unterminated s10" to "s10",
            "Cookie: pref=\"dark\"; session=s11" to "s11",
            "Authorization: Digest username=\"u\", response=\"s12\"" to "s12",
            "{\"Authorization\":\"abc\u0000s13\"}" to "s13",
            "{\"m\":\"x {\\\"cookies\\\":{\\\"s\\\":\\\"s14\\\"}} y\"}" to "s14",
            "{\"values\":[\"s15 " + "y".repeat(50) to "s15",
            "{\"h\":[{\"values\":[\"s17\"],\"name\":\"!Cookie\"}]}" to "s17",
            "{\"h\":[{\"values\":[\"s18\"],\"name\":\"?Authorization\"}]}" to "s18",
        )
        for ((text, secret) in cases) {
            val masked = CredentialMask.maskCredentialHeaders(text)
            assertTrue(!masked.contains(secret) && masked.contains(CredentialMask.REDACTED), "$secret leaked: $masked")
        }
        val prose = "Authorization header missing; x-api-key-extra: keep; authorizationX: keep"
        assertEquals(prose, CredentialMask.maskCredentialHeaders(prose))
        val inString = "{\"m\":\"Cookie: a=s16\", \"next\":\"keep\"}"
        assertEquals("{\"m\":\"Cookie: ${CredentialMask.REDACTED}\", \"next\":\"keep\"}", CredentialMask.maskCredentialHeaders(inString))
        assertEquals(
            "a\n${CredentialMask.MATCH_FAILURE_WITHHELD}\nb",
            CredentialMask.maskCredentialHeaders("a\n  string or regex match failed expected: x found: s19\nb"),
        )
    }

    @Test
    fun `a failed verification logs no recorded credential, header or cookie`() {
        val recorded = Regex("REC[A-Z]+\\d")
        val bodies = VERIFY_406_FIXTURES.flatMap { name ->
            val body = javaClass.getResource("/verify406/$name")?.readText() ?: fail("missing fixture $name")
            listOf(name to body, "$name (CRLF)" to body.replace("\n", "\r\n"))
        }
        for ((name, body) in bodies) {
            assertTrue(recorded.containsMatchIn(body), "$name carries recorded credentials")

            val masked = CredentialMask.maskCredentialHeaders(body)
            val logged = MockServerNotifier.loggedText(body + "z".repeat(MockServerNotifier.MAX_CONTENT_LENGTH))

            for (text in listOf(masked, logged)) {
                assertEquals(null, recorded.find(text)?.value, "$name: $text")
                assertTrue(text.contains("verification summary:") && Regex("\"Host\" : \\[ \"localhost:\\d+\" ]").containsMatchIn(text), "$name: $text")
            }
            assertEquals(body.contains("closest match diff:"), masked.contains(CredentialMask.DIFF_WITHHELD), name)
        }
    }

    // A 10.x server masks recorded credentials in a 406 itself; the plugin's own masking must leave that text alone.
    @Test
    fun `a report the server has already masked is read whole and masking it again changes nothing`() {
        for (name in VERIFY_406_FIXTURES) {
            val body = javaClass.getResource("/verify406/$name")?.readText() ?: fail("missing fixture $name")
            val serverMasked = body.replace(Regex("REC[A-Z]+\\d"), CredentialMask.REDACTED)
            val once = CredentialMask.maskCredentialHeaders(serverMasked)
            assertEquals(once, CredentialMask.maskCredentialHeaders(once), name)
            val error = ServerError.parse(406, serverMasked)
            assertEquals(serverMasked, error.details, name)
            assertTrue(error.message.isNotEmpty() && serverMasked.contains(error.message), name)
            assertTrue(MockServerNotifier.loggedText(serverMasked).contains("verification summary:"), name)
        }
    }

    @Test
    fun `only a bounded prefix of the text is checked before it is logged`() {
        val body = "a".repeat(2 * MockServerNotifier.MAX_LOGGED_LENGTH) + "\"values\":[".repeat(2_000) + "]".repeat(2_000)

        val logged = MockServerNotifier.loggedText(body)

        assertTrue(logged.startsWith("aaaa") && logged.endsWith("more characters not logged)"), logged.takeLast(120))
        assertTrue(CredentialMask.REDACTED !in logged)
        val pathological = "\"values\":[".repeat(700) + "]".repeat(700)
        assertEquals("(7700 characters not logged: they could not be checked for credentials)", MockServerNotifier.loggedText(pathological))
    }

    @Test
    fun `a very long credential value is masked on a small stack without throwing`() {
        val body = "{\"Cookie\":\"" + "x".repeat(5_000_000) + "\"} tail"
        var logged: String? = null
        var masked: String? = null
        var failure: Throwable? = null
        val thread = Thread(null, {
            try {
                logged = MockServerNotifier.loggedText(body)
                masked = CredentialMask.maskCredentialHeaders(body)
            } catch (t: Throwable) {
                failure = t
            }
        }, "small-stack", 512L * 1024)
        thread.start()
        thread.join()

        assertEquals(null, failure)
        assertEquals("{\"Cookie\":${CredentialMask.REDACTED}} tail", masked)
        val log = logged!!
        assertTrue(log.startsWith("{\"Cookie\":${CredentialMask.REDACTED}"), log.take(80))
    }

    @Test
    fun `MockServerNotifier is the only place a notification is created`() {
        val sourceRoot = locateMainKotlinSourceRoot()
        val offenders = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "MockServerNotifier.kt" }
            .filter { it.readText().contains("Notification(") }
            .map { it.name }
            .toList()
        assertTrue(offenders.isEmpty(), "create notifications through MockServerNotifier, which escapes them: $offenders")
    }

    private companion object {
        // 406 bodies captured from a running MockServer: recorded credential headers and cookies, and declared
        // requests with header and cookie matchers, so the closest-match diff quotes every recorded value.
        val VERIFY_406_FIXTURES = listOf(
            "authorization-matcher.txt", "content-type-matcher.txt", "cookie-header-matcher.txt",
            "cookie-matcher.txt", "session-cookie-matcher.txt", "path-only.txt", "sequence.txt",
            // A recorded cookie and header quote the summary marker, which must not end the withheld diff early.
            "summary-marker-in-values.txt",
        )
    }

    private fun renderAsHtml(html: String): String {
        val kit = HTMLEditorKit()
        val document = kit.createDefaultDocument()
        kit.read(StringReader("<html><body>$html</body></html>"), document, 0)
        return document.getText(0, document.length).trim()
    }

    private fun locateMainKotlinSourceRoot(): File {
        val candidates = listOf(
            File("src/main/kotlin/com/mockserver/jetbrains"),
            File("mockserver-jetbrains/src/main/kotlin/com/mockserver/jetbrains"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: fail("could not find the plugin's main Kotlin sources from ${File(".").absolutePath}")
    }
}
