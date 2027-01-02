package com.mockserver.jetbrains

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.fail

/** [ProblemPlacement] puts each problem of a rejected load where its pointer points in the text that was sent. */
class ProblemPlacementTest {

    private val doc = "{\n  \"httpRequest\": {\n    \"paht\": \"/orders\",\n    \"headers\": {\"a\": [\"x\", \"y\"]}\n  },\n  \"times\": 2\n}"

    private fun covered(text: String, pointer: String, kind: String? = null): String {
        val placed = ProblemPlacement.place(text, listOf(ProblemPlacement.PointerProblem(pointer, "m", kind = kind))).single()
        return text.substring(placed.start, placed.end)
    }

    @Test
    fun `marks a member key, a scalar value, an array entry and the root`() {
        assertEquals("\"paht\"", covered(doc, "/httpRequest/paht", "NOT_ALLOWED"))
        assertEquals("\"/orders\"", covered(doc, "/httpRequest/paht"))
        assertEquals("\"httpRequest\"", covered(doc, "/httpRequest"))
        assertEquals("\"y\"", covered(doc, "/httpRequest/headers/a/1"))
        assertEquals("{", covered("[{\"a\":1},{\"b\":2}]", "/1"))
        assertEquals("{", covered("  \n$doc", ""))
    }

    @Test
    fun `marks the nearest existing ancestor of a pointer that does not resolve`() {
        assertEquals("\"httpRequest\"", covered(doc, "/httpRequest/path"))
        assertEquals("\"a\"", covered(doc, "/httpRequest/headers/a/7"))
        assertEquals("\"a\"", covered(doc, "/httpRequest/headers/a/01"))
        assertEquals("{", covered(doc, "/missing/deeper"))
        assertEquals("{", covered(doc, "not-a-pointer"))
        assertEquals("\"c\"", covered("{\"a\": {\"b\": 1}, \"c\": ", "/c"))
    }

    @Test
    fun `unescapes tilde tokens and matches escaped keys`() {
        assertEquals(listOf("a/b", "c~d", "~1"), ProblemPlacement.tokens("/a~1b/c~0d/~01"))
        assertEquals("\"c~d\"", covered("{\"a/b\": {\"c~d\": 1}}", "/a~1b/c~0d", "NOT_ALLOWED"))
        assertEquals("\"p\\u0061th\"", covered("{\"p\\u0061th\": 1}", "/path", "NOT_ALLOWED"))
    }

    @Test
    fun `resolves a duplicate key to the last one, as the server reads it`() {
        val dup = "{\"a\": {\"b\": 1}, \"a\": {\"c\": 2}}"
        val placed = ProblemPlacement.place(dup, listOf(ProblemPlacement.PointerProblem("/a/b", "m"))).single()
        assertEquals(dup.lastIndexOf("\"a\""), placed.start)
        assertEquals("2", covered(dup, "/a/c"))
    }

    @Test
    fun `skips comments and trailing commas, and survives deep nesting`() {
        val jsonc = "// one\n[\n  /* first */ {\"httpRequest\": {\"paht\": \"/x\",},},\n]"
        assertEquals("\"paht\"", covered(jsonc, "/0/httpRequest/paht", "NOT_ALLOWED"))
        val deep = "[".repeat(50_000) + "]".repeat(50_000)
        assertEquals(ProblemPlacement.Span(3, 4), ProblemPlacement.resolve(deep, listOf("/0/0/0")).single())
    }

    @Test
    fun `places at most 25, in the server words with the hint and control characters escaped`() {
        val many = (0 until 40).map { ProblemPlacement.PointerProblem("/$it", "p$it") }
        assertEquals(ProblemPlacement.MAX_PLACED_PROBLEMS, ProblemPlacement.place("[]", many).size)
        val message = ProblemPlacement.message(ProblemPlacement.PointerProblem("", "bad \u202e\u0007", hint = "did you mean \"path\"?"))
        assertEquals("bad \\u202e\\u0007\nHint: did you mean \"path\"?", message)
    }

    @Test
    fun `reads the pointers of the json error form, and none from its text`() {
        val response = JsonParser.parseString(fixture("expectation-two-entries-invalid").readText()).asJsonObject
        val sent = response.getAsJsonObject("request").get("body").asString
        val json = response.getAsJsonObject("response").getAsJsonObject("json")
        val error = ServerError.parse(400, json.toString())
        val placed = ProblemPlacement.place(sent, ProblemPlacement.pointerProblems(error))
        assertEquals(listOf("\"abc\"", "123"), placed.map { sent.substring(it.start, it.end) })
        assertEquals(listOf("expected an integer, found \"abc\"", "expected a string, found 123"), placed.map { it.message })
        val text = response.getAsJsonObject("response").get("text").asString
        assertEquals(emptyList(), ProblemPlacement.pointerProblems(ServerError.parse(400, text)))
    }

    @Test
    fun `tooltips read as plain text`() {
        assertEquals("a &lt;b&gt; &amp; c<br>Hint: d", ProblemHighlights.tooltipHtml("a <b> & c\nHint: d"))
    }

    private fun fixture(name: String): File =
        listOf(File("../test-fixtures/errors/$name.json"), File("test-fixtures/errors/$name.json")).firstOrNull { it.isFile }
            ?: fail("could not find $name from ${File(".").absolutePath}")
}
