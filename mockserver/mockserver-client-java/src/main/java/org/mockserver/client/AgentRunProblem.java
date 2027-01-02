package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One reason a run or check did not pass. {@code kind} is a string, so a kind a newer server adds is kept as sent.
 *
 * @param kind           such as {@code WRONG_ORDER}, {@code OVER_BUDGET} or {@code INCOMPLETE_EVIDENCE}
 * @param location       the field of the check the problem is about, such as {@code $.expectedTools[1]}, or {@code null}
 * @param expected       what was expected, or {@code null}
 * @param found          what was found, or {@code null}
 * @param message        what went wrong
 * @param hint           how to fix it, or {@code null}
 * @param schemaProblems why the arguments failed a JSON Schema, as sent, or {@code null}
 */
public record AgentRunProblem(String kind, String location, String expected, String found, String message, String hint, JsonNode schemaProblems) {
}
