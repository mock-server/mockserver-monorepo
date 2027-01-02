package org.mockserver.client.kotlin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.`is`
import org.hamcrest.Matchers.startsWith
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockserver.client.AgentRun
import org.mockserver.client.AgentRunAssertionError
import org.mockserver.client.AgentRunCheck
import org.mockserver.client.MockServerClient
import org.mockserver.echo.http.EchoServer
import org.mockserver.model.HttpResponse.response
import org.mockserver.model.MediaType
import java.io.File

/** The agent-run DSL sends what the shared fixtures send and returns or raises MockServer's answer. */
class AgentRunDslTest {

    private val objectMapper = ObjectMapper()
    private lateinit var echoServer: EchoServer
    private lateinit var client: MockServerClient

    @BeforeEach
    fun start() {
        echoServer = EchoServer(false)
        client = MockServerClient("localhost", echoServer.port)
    }

    @AfterEach
    fun stop() {
        echoServer.stop()
    }

    private fun fixture(name: String): JsonNode =
        objectMapper.readTree(File("../../test-fixtures/agent-runs/$name.json"))

    private fun answer(fixture: JsonNode): String {
        val body = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(fixture.path("response").path("json"))
        echoServer.withNextResponse(response().withStatusCode(fixture.path("response").path("status").asInt()).withBody(body, MediaType.JSON_UTF_8))
        return body
    }

    // EchoServer hands each request out once
    private fun sentBody(path: String? = null): JsonNode {
        val request = echoServer.lastRequest
        path?.let { assertThat(request.path.value, `is`(it)) }
        return objectMapper.readTree(request.bodyAsString)
    }

    @Test
    fun `verifyAgentRun sends only what the block sets and returns the verdict`() {
        val fixture = fixture("verifyAgentRun-pass")
        answer(fixture)

        val result = client.verifyAgentRun {
            provider = "AUTO"
            run = AgentRun.header("x-eval-run", "paris-3")
            order = AgentRunCheck.Order.IN_ORDER
            expectTool("search") { arguments = mapOf("city" to "Paris") }
            expectTool("book") { maxCalls = 1 }
            maxToolCalls = 4
            maxCostUsd = 0.05
        }

        assertThat(sentBody("/mockserver/llm/verifyAgentRun"), `is`(fixture.path("request").path("body")))
        assertThat(result.passed(), `is`(true))
        assertThat(result.observed().toolCalls(), `is`(listOf("search", "book")))
    }

    @Test
    fun `verifyAgentRun raises an inconclusive run in MockServer's words and checkAgentRun returns it`() {
        val fixture = fixture("verifyAgentRun-inconclusive")
        val body = answer(fixture)

        val error = assertThrows<AgentRunAssertionError> {
            client.verifyAgentRun { provider = "AUTO"; run = AgentRun.header("x-eval-run", "local-1"); maxCostUsd = 0.05 }
        }

        assertThat(error.message, `is`(fixture.path("response").path("json").path("text").asText()))
        assertThat(error.message, startsWith("INCONCLUSIVE: "))
        assertThat(error.body, `is`(body))
        sentBody("/mockserver/llm/verifyAgentRun")

        answer(fixture)
        val result = client.checkAgentRun { provider = "AUTO"; run = AgentRun.header("x-eval-run", "local-1"); maxCostUsd = 0.05 }
        assertThat(sentBody(), `is`(fixture.path("request").path("body")))
        assertThat(result.passed(), `is`(false))
        assertThat(result.result(), `is`("INCONCLUSIVE"))
        assertThat(result.problems()[0].kind(), `is`("INCOMPLETE_EVIDENCE"))
    }

    @Test
    fun `an order a newer server adds is sent by name`() {
        answer(fixture("verifyAgentRun-pass"))
        client.checkAgentRun { order = AgentRunCheck.Order.STRICT; orderName = "SUBSEQUENCE" }
        assertThat(sentBody().toString(), `is`("""{"order":"SUBSEQUENCE"}"""))
    }

    @Test
    fun `an empty expectedTools is sent only when asked for`() {
        answer(fixture("verifyAgentRun-pass"))
        client.checkAgentRun { run = AgentRun.header("x-eval-run", "paris-3"); order = AgentRunCheck.Order.STRICT; expectNoTools() }
        assertThat(sentBody().toString(), `is`("""{"run":{"source":"header","name":"x-eval-run","value":"paris-3"},"order":"STRICT","expectedTools":[]}"""))

        answer(fixture("verifyAgentRun-pass"))
        client.checkAgentRun { run = AgentRun.header("x-eval-run", "paris-3") }
        assertThat(sentBody().toString(), `is`("""{"run":{"source":"header","name":"x-eval-run","value":"paris-3"}}"""))
    }

    @Test
    fun `the older checks and explain send the fixtures' bodies`() {
        val run = AgentRun.header("x-eval-run", "paris-3")

        var fixture = fixture("verifyToolCall-fail")
        answer(fixture)
        val toolCall = client.checkToolCall { provider = "OPENAI"; toolName = "cancel"; this.run = run }
        assertThat(sentBody(), `is`(fixture.path("request").path("body")))
        assertThat(toolCall.passed(), `is`(false))

        fixture = fixture("verifyToolCall-fail")
        answer(fixture)
        val error = assertThrows<AgentRunAssertionError> { client.verifyToolCall { provider = "OPENAI"; toolName = "cancel"; this.run = run } }
        assertThat(error.message, `is`(fixture.path("response").path("json").path("text").asText()))
        assertThat(toolCall.result(), `is`("FAIL"))
        assertThat(toolCall.problems()[0].kind(), `is`("MISSING_CALL"))
        assertThat(sentBody("/mockserver/llm/verifyToolCall"), `is`(fixture.path("request").path("body")))

        fixture = fixture("verifyCostBudget-pass")
        answer(fixture)
        assertThat(client.verifyCostBudget { provider = "OPENAI"; maxCostUsd = 0.05; this.run = run }.passed(), `is`(true))
        assertThat(sentBody(), `is`(fixture.path("request").path("body")))

        fixture = fixture("verifyStructuredOutput-fail")
        answer(fixture)
        val output = client.checkStructuredOutput { provider = "OPENAI"; schema = """{"type": "object", "required": ["price"]}"""; this.run = run }
        assertThat(sentBody(), `is`(fixture.path("request").path("body")))
        assertThat(output.json().path("nonConforming").asInt(), `is`(1))

        fixture = fixture("explainAgentRun")
        answer(fixture)
        val summary = client.explainAgentRun { provider = "OPENAI"; this.run = run }
        assertThat(sentBody(), `is`(fixture.path("request").path("body")))
        assertThat(summary.path("toolCallSequence").toString(), `is`("""["search","book"]"""))
    }

    @Test
    fun `empty and zero values are sent as written and only unset ones are left out`() {
        val cases = objectMapper.readTree(File("../../test-fixtures/agent-runs/requests/empty-and-zero-values.json")).path("cases")
            .associateBy { it.path("name").asText() }
        val empty = AgentRun("", "", "")
        val byValue = Comparator<JsonNode> { a, b ->
            if (a.isNumber && b.isNumber) a.decimalValue().compareTo(b.decimalValue()) else if (a == b) 0 else 1
        }
        val checked = mutableSetOf<String>()
        fun assertSent(name: String, path: String, expected: JsonNode = cases.getValue(name).path("body")) {
            checked += name
            val body = sentBody("/mockserver/llm/$path")
            assertThat("$name sent $body", body.equals(byValue, expected), `is`(true))
        }
        fun accepted() = echoServer.withNextResponse(response().withStatusCode(202).withBody("{}", MediaType.JSON_UTF_8))

        accepted()
        client.checkAgentRun {
            provider = ""; run = empty; order = AgentRunCheck.Order.STRICT; expectNoTools()
            maxToolCalls = 0; maxCostUsd = 0; path = ""; model = ""
        }
        assertSent("verifyAgentRun-empty-values", "verifyAgentRun")

        accepted()
        client.checkAgentRun { orderName = ""; expectTool("") { arguments = emptyMap<String, Any>(); minCalls = 0; maxCalls = 0 }; maxCostUsd = 0.0 }
        assertSent("verifyAgentRun-zero-tool", "verifyAgentRun")

        accepted()
        client.checkAgentRun { }
        assertSent("verifyAgentRun-unset", "verifyAgentRun")

        accepted()
        client.checkToolCall { provider = ""; toolName = ""; argumentsRegex = ""; atLeast = 0; atMost = 0; path = ""; run = empty }
        assertSent("verifyToolCall-empty-values", "verifyToolCall")

        accepted()
        client.checkCostBudget { provider = ""; maxCostUsd = 0; model = ""; path = ""; run = empty }
        assertSent("verifyCostBudget-empty-values", "verifyCostBudget")

        accepted()
        client.checkCostBudget { }
        assertSent("verifyCostBudget-unset", "verifyCostBudget")

        accepted()
        client.checkStructuredOutput { provider = ""; schema = emptyMap<String, Any>(); path = ""; run = empty }
        assertSent("verifyStructuredOutput-empty-values", "verifyStructuredOutput")

        echoServer.withNextResponse(response().withStatusCode(200).withBody("{}", MediaType.JSON_UTF_8))
        client.explainAgentRun { provider = ""; path = ""; run = empty }
        assertSent("explainAgentRun-empty-values", "explainAgentRun")

        echoServer.withNextResponse(response().withStatusCode(200).withBody("{}", MediaType.JSON_UTF_8))
        client.explainAgentRun { }
        assertSent("explainAgentRun-unset", "explainAgentRun")

        assertThat(checked, `is`(cases.keys))
    }
}
