package com.mockserver.jetbrains

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import java.io.File
import java.io.StringReader
import javax.swing.text.html.HTMLEditorKit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [ServerError.parse] against the shared `test-fixtures/errors` cases every client and UI reads, an older (9.4.1)
 * server's plain text, and what [MockServerNotifier] shows for a server error: masked, escaped and bounded.
 */
class ServerErrorTest {

    @Test
    fun `every shared error fixture reads the same from its text and its json body`() {
        val fixtures = fixtureFiles()
        assertTrue(fixtures.size >= 12, "expected the shared error fixtures, found ${fixtures.map { it.name }}")
        for (file in fixtures) {
            val response = JsonParser.parseString(file.readText()).asJsonObject.getAsJsonObject("response")
            val status = response.get("status").asInt
            val json = response.getAsJsonObject("json")
            val text = response.get("text").asString
            val expectedProblems = json.getAsJsonArray("problems")?.map { it.asJsonObject } ?: emptyList()

            val fromJson = ServerError.parse(status, Gson().toJson(json))
            val fromText = ServerError.parse(status, text)

            assertEquals(json.get("message").asString, fromJson.message, file.name)
            assertEquals(json.get("kind").asString, fromJson.kind, file.name)
            assertEquals(json.string("fix"), fromJson.fix, file.name)
            assertEquals(json.string("docs"), fromJson.docs, file.name)
            assertEquals(text.takeIf { it.trim() != fromJson.message.trim() }, fromJson.details, file.name)

            if (status == 406) {
                // A verification report is sent as written: its first line is the message and it has no kind line.
                assertEquals(text.lineSequence().first { it.isNotBlank() }.trim(), fromText.message, file.name)
                assertNull(fromText.kind, file.name)
                assertEquals(text, fromText.details, file.name)
                continue
            }
            assertEquals(json.get("message").asString, fromText.message, file.name)
            assertEquals(json.get("kind").asString, fromText.kind, file.name)
            assertEquals(json.string("fix"), fromText.fix, file.name)
            assertEquals(json.string("docs"), fromText.docs, file.name)
            for (parsed in listOf(fromJson, fromText)) {
                val inMessage = expectedProblems.size == 1 && parsed.message.endsWith(headline(expectedProblems[0]))
                if (inMessage) {
                    assertEquals(emptyList<ServerError.Problem>(), parsed.problems, file.name)
                    assertEquals(expectedProblems[0].string("hint"), parsed.hint, file.name)
                } else {
                    assertEquals(expectedProblems.map(::headline), parsed.problems.map { it.headline }, file.name)
                    assertEquals(expectedProblems.map { it.string("hint") }, parsed.problems.map { it.hint }, file.name)
                    assertNull(parsed.hint, file.name)
                }
                assertTrue(parsed.summary().startsWith(parsed.message), file.name)
            }
        }
    }

    @Test
    fun `the fixtures' fields reach the notification summary`() {
        val unknownField = fixture("expectation-unknown-field.json")
        assertEquals(
            "incorrect expectation json format: \$.httpRequest.paht: field is not allowed, the schema does not allow additional properties\n" +
                "Hint: did you mean \"path\"?",
            ServerError.parse(400, unknownField.text).summary(),
        )
        val twoEntries = ServerError.parse(400, fixture("expectation-two-entries-invalid.json").text)
        assertEquals(listOf("\$[0].httpResponse.statusCode", "\$[1].httpRequest.path"), ServerError.parse(400, fixture("expectation-two-entries-invalid.json").json).problems.map { it.location })
        assertEquals(
            "incorrect expectation json format: 2 errors\n" +
                " - \$[0].httpResponse.statusCode: expected an integer, found \"abc\"\n" +
                " - \$[1].httpRequest.path: expected a string, found 123\n" +
                "Fix: correct each problem listed and send the expectation again",
            twoEntries.summary(),
        )
        assertEquals("/0/httpResponse/statusCode", ServerError.parse(400, fixture("expectation-two-entries-invalid.json").json).problems[0].pointer)
        assertEquals(
            "incorrect expectation json format: 2 errors\n - \$[0].httpResponse.statusCode: expected an integer, found \"abc\"\n - and 1 more not shown\n" +
                "Fix: correct each problem listed and send the expectation again",
            twoEntries.summary(maxProblems = 1),
        )
        val notReceived = ServerError.parse(406, fixture("verify-not-received.json").text)
        assertEquals("Request not found at least once, expected:<{", notReceived.message)
        assertEquals("Request not found at least once", ServerError.parse(406, fixture("verify-not-received.json").json).message)
    }

    @Test
    fun `a 9_4_1 server's plain-text error is readable`() {
        val body = "incorrect expectation json format for:\n\n  {\n    \"httpRequest\" : {\n      \"paths\" : \"/somePath\"\n    }\n  }\n\n" +
            " schema validation errors:\n\n  1 error:\n   - \$.httpRequest.paths: is not defined in the schema\n\n" +
            "  see: https://app.swaggerhub.com/apis/jamesdbloom/mock-server-openapi/5.15.x\n"

        val error = ServerError.parse(400, body)

        assertEquals("incorrect expectation json format for:", error.message)
        assertNull(error.kind)
        assertEquals(listOf(ServerError.Problem(message = "is not defined in the schema", headline = "\$.httpRequest.paths: is not defined in the schema", location = "\$.httpRequest.paths")), error.problems)
        assertEquals(body, error.details)
        assertEquals("incorrect expectation json format for:\n - \$.httpRequest.paths: is not defined in the schema", error.summary())
        assertTrue(error.isFeatureUnavailable.not())
    }

    @Test
    fun `older JSON envelopes and empty bodies keep the server's words`() {
        assertEquals(ServerError(status = 500, message = "HTTP 500", body = ""), ServerError.parse(500, null))
        assertEquals("HTTP 404", ServerError.parse(404, "  \n").message)

        val multiLine = ServerError.parse(400, """{"error":"first line\nsecond line","hint":"h","fix":"f"}""")
        assertEquals("first line", multiLine.message)
        assertEquals("first line\nsecond line", multiLine.details)
        assertEquals("h", multiLine.hint)
        assertEquals("f", multiLine.fix)

        assertEquals("nested", ServerError.parse(400, """{"error":{"message":"nested"}}""").message)
        assertEquals("just a message", ServerError.parse(400, """{"message":"just a message"}""").message)
        assertNull(ServerError.parse(400, """{"message":"just a message"}""").details)

        val unknownShape = ServerError.parse(502, """{"status":"down"}""")
        assertEquals("HTTP 502", unknownShape.message)
        assertEquals("""{"status":"down"}""", unknownShape.details)

        assertEquals("[1,2]", ServerError.parse(400, "[1,2]").message)
        assertEquals("{not json", ServerError.parse(400, "{not json").message)
    }

    @Test
    fun `house text reads every part the server writes`() {
        val body = "unknown setting \"maxExpectationz\"\n" +
            " - \$.a: first\n   hint: try b\n - \$.c: second\n - and 7 more not shown\n" +
            "fix: correct the name\nexample:\n  {\n    \"x\" : 1\n  }\nsetting: maxExpectationz=a=b\ncorrelation id: abc-123\n" +
            "kind: UNKNOWN_SETTING\ndocs: https://www.mock-server.com/mock_server/errors.html#UNKNOWN_SETTING\n"

        val error = ServerError.parse(400, body)

        assertEquals("unknown setting \"maxExpectationz\"", error.message)
        assertEquals("UNKNOWN_SETTING", error.kind)
        assertEquals(listOf("\$.a: first" to "try b", "\$.c: second" to null), error.problems.map { it.headline to it.hint })
        assertEquals(7, error.problemsNotShown)
        assertEquals("correct the name", error.fix)
        assertEquals("{\n  \"x\" : 1\n}", error.example)
        assertEquals(ServerError.Setting("maxExpectationz", "a=b"), error.setting)
        assertEquals("abc-123", error.correlationId)
        assertEquals("https://www.mock-server.com/mock_server/errors.html#UNKNOWN_SETTING", error.docs)
        assertEquals(body, error.details)
        assertTrue(error.summary().contains("\n - and 7 more not shown\n"), error.summary())
    }

    @Test
    fun `feature unavailable is read from the kind and the status, not the text`() {
        fun house(status: Int, kind: String) = ServerError.parse(status, """{"message":"m","kind":"$kind"}""")
        assertTrue(house(404, "UNKNOWN_ENDPOINT").isFeatureUnavailable)
        assertTrue(house(403, "FEATURE_DISABLED").isFeatureUnavailable)
        assertTrue(house(501, "NOT_SUPPORTED").isFeatureUnavailable)
        assertFalse(house(404, "NOT_FOUND").isFeatureUnavailable)
        assertTrue(ServerError.parse(404, "").isFeatureUnavailable)
        assertTrue(ServerError.parse(501, "not implemented").isFeatureUnavailable)
        assertFalse(ServerError.parse(400, "404 Not Found").isFeatureUnavailable)
    }

    @Test
    fun `a credential in a server error is masked in everything the notifier shows`() {
        val secret = "abcdefgh123"
        val bodies = listOf(
            "incorrect expectation json format for:\n\n  Authorization: Bearer $secret\n\n - \$.httpRequest.paths: is not defined",
            """{"error":"rejected","message":"rejected request with Authorization: Bearer $secret","kind":"INVALID_EXPECTATION",""" +
                """"text":"rejected request with Authorization: Bearer $secret\nkind: INVALID_EXPECTATION\ndocs: d"}""",
            "Request not found, expected:<{\n  \"headers\" : {\n    \"Authorization\" : [ \"Bearer $secret\" ]\n  }\n}> but was:<[]>",
        )
        for (body in bodies) {
            val error = ServerError.parse(400, body)
            val shown = MockServerNotifier.serverErrorText(error, lead = "Failed: ")
            val details = MockServerNotifier.serverErrorDetails(error)
            for (text in listOfNotNull(shown, MockServerNotifier.balloonContent(shown), details)) {
                assertFalse(text.contains(secret), "leaked: $text")
            }
            assertTrue(details!!.contains(CredentialMask.REDACTED), details)
            assertTrue(shown.startsWith("Failed: "), shown)
        }
    }

    @Test
    fun `a failed verification shows its first line and opens the report with no recorded credential`() {
        val recorded = Regex("REC[A-Z]+\\d")
        for (name in listOf("authorization-matcher.txt", "cookie-header-matcher.txt", "session-cookie-matcher.txt", "sequence.txt")) {
            val body = javaClass.getResource("/verify406/$name")?.readText() ?: fail("missing fixture $name")
            val error = ServerError.parse(406, body)

            val shown = MockServerNotifier.serverErrorText(error, lead = "A declared request was not received — ")
            val details = MockServerNotifier.serverErrorDetails(error)!!

            assertEquals("A declared request was not received — " + body.lineSequence().first().trim(), shown, name)
            assertEquals(null, recorded.find(details)?.value, name)
            assertTrue(details.contains("verification summary:"), name)
        }
    }

    @Test
    fun `markup in a server error renders as literal text`() {
        val message = """bad <img src=x onerror='alert(1)'><a href="https://evil.example">click</a> &amp;"""
        val error = ServerError.parse(400, """{"message":${Gson().toJson(message)},"kind":"INVALID_EXPECTATION"}""")

        val html = MockServerNotifier.balloonContent(MockServerNotifier.serverErrorText(error))

        assertFalse(html.contains("<img") || html.contains("<a "), html)
        assertEquals(message, renderAsHtml(html))
        assertEquals("a &lt;b&gt;<br>Hint: c", MockServerNotifier.balloonContent("a <b>\nHint: c"))
    }

    @Test
    fun `control and bidi characters in a server error are shown escaped`() {
        val error = ServerError.parse(400, "safe \u202eevil\u2066 \u001B[31mred\u0000 \u0085 done\nsecond\tline")

        val shown = MockServerNotifier.serverErrorText(error)
        val details = MockServerNotifier.serverErrorDetails(error)!!

        assertEquals("safe \\u202eevil\\u2066 \\u001b[31mred\\u0000 \\u0085 done", shown)
        assertEquals("safe \\u202eevil\\u2066 \\u001b[31mred\\u0000 \\u0085 done\nsecond\tline", details)
        assertEquals("a\\u200eb\\u061cc\\u007fd", ServerError.visibleText("a\u200eb\u061cc\u007Fd"))
    }

    @Test
    fun `a long server error is bounded in the balloon and in its full text`() {
        val error = ServerError.parse(400, "first\n" + "x".repeat(MockServerNotifier.MAX_DETAILS_LENGTH * 3))

        val details = MockServerNotifier.serverErrorDetails(error)!!

        assertTrue(details.length < MockServerNotifier.MAX_DETAILS_LENGTH + 100, "length ${details.length}")
        assertTrue(details.endsWith("more characters not shown)"), details.takeLast(80))
        val long = ServerError.parse(400, """{"message":"${"y".repeat(2_000)}","kind":"INVALID_EXPECTATION"}""")
        assertTrue(MockServerNotifier.balloonContent(MockServerNotifier.serverErrorText(long)).endsWith("(truncated, more in idea.log)"))
        assertNull(MockServerNotifier.serverErrorDetails(ServerError.parse(400, "one line")))
    }

    @Test
    fun `server errors are turned into messages only through ServerError`() {
        val sourceRoot = listOf(File("src/main/kotlin/com/mockserver/jetbrains"), File("mockserver-jetbrains/src/main/kotlin/com/mockserver/jetbrains"))
            .firstOrNull { it.isDirectory } ?: fail("could not find the plugin's main Kotlin sources from ${File(".").absolutePath}")
        val offenders = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.readText().contains("MockServer returned") }
            .map { it.name }
            .toList()
        assertTrue(offenders.isEmpty(), "show a failed response with MockServerNotifier.serverError: $offenders")
    }

    private class Fixture(val text: String, val json: String)

    private fun fixture(name: String): Fixture {
        val response = JsonParser.parseString(File(fixtureDirectory(), name).readText()).asJsonObject.getAsJsonObject("response")
        return Fixture(response.get("text").asString, Gson().toJson(response.getAsJsonObject("json")))
    }

    private fun fixtureFiles(): List<File> =
        fixtureDirectory().listFiles { file -> file.isFile && file.extension == "json" }?.sortedBy { it.name } ?: emptyList()

    private fun fixtureDirectory(): File =
        listOf(File("../test-fixtures/errors"), File("test-fixtures/errors")).firstOrNull { it.isDirectory }
            ?: fail("could not find test-fixtures/errors from ${File(".").absolutePath}")

    private fun headline(problem: JsonObject): String =
        (problem.string("location")?.let { "$it: " } ?: "") + problem.get("message").asString + (problem.string("branch")?.let { " ($it)" } ?: "")

    private fun JsonObject.string(field: String): String? = get(field)?.takeIf { it.isJsonPrimitive }?.asString

    private fun renderAsHtml(html: String): String {
        val kit = HTMLEditorKit()
        val document = kit.createDefaultDocument()
        kit.read(StringReader("<html><body>$html</body></html>"), document, 0)
        return document.getText(0, document.length).trim()
    }
}
