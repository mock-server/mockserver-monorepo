package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * MockServer's verdict on one agent run, from {@link MockServerClient#verifyAgentRun(AgentRunCheck)} or
 * {@link MockServerClient#checkAgentRun(AgentRunCheck)}. {@code passed} is true only when MockServer answered
 * {@code 202}. {@code result} is {@code PASS}, {@code FAIL} or {@code INCONCLUSIVE} (MockServer could not see enough
 * of the run to decide, which is not a pass), or a verdict a newer server added; {@code json} holds the whole answer.
 *
 * @param statusCode the HTTP status MockServer answered: {@code 202} or {@code 406}
 * @param passed     whether the run passed every check
 * @param result     the verdict as MockServer named it
 * @param run        the run that was checked, with credential values masked
 * @param summary    one line on what was found
 * @param text       the verdict as MockServer words it for a failure message: the summary, then each problem
 * @param observed   what the recorded run did
 * @param problems   why the run did not pass, empty when it did
 * @param json       the whole answer, including fields this client does not know
 */
public record AgentRunVerdict(
    int statusCode,
    boolean passed,
    String result,
    AgentRun run,
    String summary,
    String text,
    AgentRunObserved observed,
    List<AgentRunProblem> problems,
    JsonNode json
) {

    static AgentRunVerdict fromJson(int statusCode, JsonNode json) {
        JsonNode observed = json.path("observed");
        List<String> toolCalls = new ArrayList<>();
        observed.path("toolCalls").forEach(call -> toolCalls.add(call.asText()));
        List<AgentRunProblem> problems = problems(json);
        return new AgentRunVerdict(
            statusCode,
            statusCode == 202,
            text(json, "result"),
            AgentRun.fromJson(json.get("run")),
            text(json, "summary"),
            text(json, "text"),
            new AgentRunObserved(integer(observed, "modelCalls"), integer(observed, "toolCallCount"), Collections.unmodifiableList(toolCalls),
                decimal(observed, "costUsd"), decimal(observed, "costLowUsd"), text(observed, "priceSource"), text(observed, "pricesAsOf")),
            problems,
            json
        );
    }

    static List<AgentRunProblem> problems(JsonNode json) {
        List<AgentRunProblem> problems = new ArrayList<>();
        for (JsonNode problem : json.path("problems")) {
            problems.add(new AgentRunProblem(text(problem, "kind"), text(problem, "location"), text(problem, "expected"), text(problem, "found"),
                text(problem, "message"), text(problem, "hint"), problem.has("schemaProblems") ? problem.get("schemaProblems") : null));
        }
        return Collections.unmodifiableList(problems);
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static Integer integer(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.intValue() : null;
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.decimalValue() : null;
    }
}
