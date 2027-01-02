package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * MockServer's answer to {@link MockServerClient#checkToolCall(ToolCallCheck)},
 * {@link MockServerClient#checkCostBudget(CostBudgetCheck)} or
 * {@link MockServerClient#checkStructuredOutput(StructuredOutputCheck)}. {@code passed} is true only when MockServer
 * answered {@code 202}. {@code result} is {@code PASS}, {@code FAIL} or {@code INCONCLUSIVE} (MockServer could not see
 * enough to decide, which is not a pass), or a verdict a newer server added; {@code json} holds the whole answer,
 * including each check's own fields.
 *
 * @param statusCode the HTTP status MockServer answered: {@code 202} or {@code 406}
 * @param passed     whether the check passed
 * @param result     the verdict as MockServer named it
 * @param summary    one line on what was found
 * @param text       the verdict as MockServer words it for a failure message
 * @param problems   why the check did not pass, empty when it did
 * @param json       the whole answer
 */
public record AgentCheckResult(int statusCode, boolean passed, String result, String summary, String text,
                               List<AgentRunProblem> problems, JsonNode json) {

    static AgentCheckResult fromJson(int statusCode, JsonNode json) {
        return new AgentCheckResult(statusCode, statusCode == 202, AgentRunVerdict.text(json, "result"), AgentRunVerdict.text(json, "summary"),
            AgentRunVerdict.text(json, "text"), AgentRunVerdict.problems(json), json);
    }
}
