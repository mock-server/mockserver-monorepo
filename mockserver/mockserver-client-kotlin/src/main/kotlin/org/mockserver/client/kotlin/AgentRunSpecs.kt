package org.mockserver.client.kotlin

import com.fasterxml.jackson.databind.JsonNode
import org.mockserver.client.AgentCheckResult
import org.mockserver.client.AgentRun
import org.mockserver.client.AgentRunCheck
import org.mockserver.client.AgentRunExplainRequest
import org.mockserver.client.AgentRunVerdict
import org.mockserver.client.CostBudgetCheck
import org.mockserver.client.ExpectedTool
import org.mockserver.client.MockServerClient
import org.mockserver.client.StructuredOutputCheck
import org.mockserver.client.ToolCallCheck
import java.math.BigDecimal

/**
 * Verifies one agent run: the tools the model asked for, in what order and how often, and what its model calls
 * cost. Only what the block sets is sent; MockServer applies its defaults. Needs MockServer 10.0.0 or later.
 *
 * ```
 * mockServer.verifyAgentRun {
 *     run = AgentRun.header("x-eval-run", "paris-3")
 *     expectTool("search") { arguments = """{"city": "Paris"}""" }
 *     expectTool("book") { maxCalls = 1 }
 *     maxCostUsd = 0.05
 * }
 * ```
 *
 * @throws org.mockserver.client.AgentRunAssertionError if the run failed a check, or MockServer could not see enough of
 * it to decide (`INCONCLUSIVE`); the message is MockServer's `text` and `body` is the verdict as sent
 */
public fun MockServerClient.verifyAgentRun(block: AgentRunCheckSpec.() -> Unit): AgentRunVerdict =
    verifyAgentRun(AgentRunCheckSpec().apply(block).build())

/** Checks one agent run as [verifyAgentRun] does, returning the verdict whether or not it passed. */
public fun MockServerClient.checkAgentRun(block: AgentRunCheckSpec.() -> Unit): AgentRunVerdict =
    checkAgentRun(AgentRunCheckSpec().apply(block).build())

/** Verifies how often the recorded requests called one tool. @throws org.mockserver.client.AgentRunAssertionError if it was not as expected */
public fun MockServerClient.verifyToolCall(block: ToolCallCheckSpec.() -> Unit): AgentCheckResult =
    verifyToolCall(ToolCallCheckSpec().apply(block).build())

/** Checks one tool's calls as [verifyToolCall] does, returning MockServer's answer whether or not it passed. */
public fun MockServerClient.checkToolCall(block: ToolCallCheckSpec.() -> Unit): AgentCheckResult =
    checkToolCall(ToolCallCheckSpec().apply(block).build())

/** Verifies that the recorded model calls cost at most a budget. @throws org.mockserver.client.AgentRunAssertionError if they cost more or could not be priced */
public fun MockServerClient.verifyCostBudget(block: CostBudgetCheckSpec.() -> Unit): AgentCheckResult =
    verifyCostBudget(CostBudgetCheckSpec().apply(block).build())

/** Checks the cost as [verifyCostBudget] does, returning MockServer's answer whether or not it passed. */
public fun MockServerClient.checkCostBudget(block: CostBudgetCheckSpec.() -> Unit): AgentCheckResult =
    checkCostBudget(CostBudgetCheckSpec().apply(block).build())

/** Verifies that the recorded model output conforms to a JSON Schema. @throws org.mockserver.client.AgentRunAssertionError if it does not */
public fun MockServerClient.verifyStructuredOutput(block: StructuredOutputCheckSpec.() -> Unit): AgentCheckResult =
    verifyStructuredOutput(StructuredOutputCheckSpec().apply(block).build())

/** Checks the output as [verifyStructuredOutput] does, returning MockServer's answer whether or not it passed. */
public fun MockServerClient.checkStructuredOutput(block: StructuredOutputCheckSpec.() -> Unit): AgentCheckResult =
    checkStructuredOutput(StructuredOutputCheckSpec().apply(block).build())

/** Summarises one recorded agent run: its turns, ordered tool calls, tool results and call graph. */
public fun MockServerClient.explainAgentRun(block: AgentRunExplainSpec.() -> Unit): JsonNode =
    explainAgentRun(AgentRunExplainSpec().apply(block).build())

private fun decimal(value: Number?): BigDecimal? = when (value) {
    null -> null
    is BigDecimal -> value
    else -> BigDecimal(value.toString())
}

/** The checks of [verifyAgentRun]; unset properties are not sent. */
@MockServerDsl
public class AgentRunCheckSpec internal constructor() {

    /** The LLM provider, such as `"OPENAI"`, or `"AUTO"`. */
    public var provider: String? = null

    /** The run, such as `AgentRun.header("x-eval-run", "paris-3")`. */
    public var run: AgentRun? = null

    /** How the expected tools are compared with the calls. */
    public var order: AgentRunCheck.Order? = null

    /** The order by name, for one a newer server adds; sent instead of [order] when set. */
    public var orderName: String? = null

    public var maxToolCalls: Int? = null

    /** The most the run's model calls may cost, in USD, at list prices. */
    public var maxCostUsd: Number? = null

    /** Only model calls whose path matches this, exactly or as a regex. */
    public var path: String? = null

    /** The model to price every call at. */
    public var model: String? = null

    private var expectedTools: MutableList<ExpectedTool>? = null

    /** A tool the run should call, in the order given. */
    public fun expectTool(name: String, block: ExpectedToolSpec.() -> Unit = {}) {
        val spec = ExpectedToolSpec().apply(block)
        val tools = expectedTools ?: mutableListOf<ExpectedTool>().also { expectedTools = it }
        tools += AgentRunCheck.expectedTool(name)
            .withArguments(spec.arguments)
            .withMinCalls(spec.minCalls)
            .withMaxCalls(spec.maxCalls)
    }

    /** Sends an empty `expectedTools`: with `order = STRICT` the run must make no tool calls. */
    public fun expectNoTools() {
        expectedTools = mutableListOf()
    }

    internal fun build(): AgentRunCheck {
        val check = AgentRunCheck.agentRunCheck()
            .withProvider(provider)
            .withRun(run)
            .withOrder(order)
            .withMaxToolCalls(maxToolCalls)
            .withMaxCostUsd(decimal(maxCostUsd))
            .withPath(path)
            .withModel(model)
        orderName?.let { check.withOrder(it) }
        expectedTools?.let { check.withExpectedTools(*it.toTypedArray()) }
        return check
    }
}

/** One expected tool; unset properties are not sent. */
@MockServerDsl
public class ExpectedToolSpec internal constructor() {

    /** A JSON object the arguments must contain, or a body matcher, as a `JsonNode`, JSON text or a `Map`. */
    public var arguments: Any? = null

    public var minCalls: Int? = null

    public var maxCalls: Int? = null
}

/** The check of [verifyToolCall]; unset properties are not sent. */
@MockServerDsl
public class ToolCallCheckSpec internal constructor() {
    public var provider: String? = null
    public var toolName: String? = null

    /** A Java regex the call's argument JSON must match. */
    public var argumentsRegex: String? = null
    public var atLeast: Int? = null
    public var atMost: Int? = null
    /** Only model calls whose path matches this, exactly or as a regex. */
    public var path: String? = null
    public var run: AgentRun? = null

    internal fun build(): ToolCallCheck = ToolCallCheck.toolCallCheck()
        .withProvider(provider)
        .withToolName(toolName)
        .withArgumentsRegex(argumentsRegex)
        .withAtLeast(atLeast)
        .withAtMost(atMost)
        .withPath(path)
        .withRun(run)
}

/** The check of [verifyCostBudget]; unset properties are not sent. */
@MockServerDsl
public class CostBudgetCheckSpec internal constructor() {
    public var provider: String? = null
    public var maxCostUsd: Number? = null

    /** The model to price every response at. */
    public var model: String? = null
    /** Only model calls whose path matches this, exactly or as a regex. */
    public var path: String? = null
    public var run: AgentRun? = null

    internal fun build(): CostBudgetCheck = CostBudgetCheck.costBudgetCheck()
        .withProvider(provider)
        .withMaxCostUsd(decimal(maxCostUsd))
        .withModel(model)
        .withPath(path)
        .withRun(run)
}

/** The check of [verifyStructuredOutput]; unset properties are not sent. */
@MockServerDsl
public class StructuredOutputCheckSpec internal constructor() {
    public var provider: String? = null

    /** The JSON Schema, as a `JsonNode`, JSON text or a `Map`. */
    public var schema: Any? = null
    /** Only model calls whose path matches this, exactly or as a regex. */
    public var path: String? = null
    public var run: AgentRun? = null

    internal fun build(): StructuredOutputCheck = StructuredOutputCheck.structuredOutputCheck()
        .withProvider(provider)
        .withSchema(schema)
        .withPath(path)
        .withRun(run)
}

/** The run [explainAgentRun] summarises; unset properties are not sent. */
@MockServerDsl
public class AgentRunExplainSpec internal constructor() {
    public var provider: String? = null
    /** Only model calls whose path matches this, exactly or as a regex. */
    public var path: String? = null
    public var run: AgentRun? = null

    internal fun build(): AgentRunExplainRequest = AgentRunExplainRequest.agentRunExplainRequest()
        .withProvider(provider)
        .withPath(path)
        .withRun(run)
}
