package org.mockserver.llm.analysis;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.analysis.AgentRunFixtures.Wire;
import org.mockserver.llm.analysis.AgentRunVerdict.Problem.Kind;
import org.mockserver.llm.analysis.AgentRunVerdict.Result;
import org.mockserver.llm.cost.LlmPricing;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Completion;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.Provider;
import org.mockserver.scheduler.Scheduler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.llm.analysis.AgentRunFixtures.searchThenBook;
import static org.mockserver.llm.analysis.AgentRunFixtures.streamedByMock;
import static org.mockserver.llm.analysis.AgentRunFixtures.textCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.toolCallCompletion;

/**
 * Every order mode against every supported provider's request and response format, whole and streamed: the requests in
 * each provider's own request shape, the responses encoded by the provider's live codec.
 */
public class AgentRunVerifierProviderTableTest {

    private static final Configuration CONFIGURATION = configuration();
    private static final AgentRunVerifier.Loss NO_LOSS = new AgentRunVerifier.Loss(0, 0);
    private static MockServerEventLog eventLog;
    private static AgentRunVerifier verifier;

    @BeforeClass
    public static void createVerifier() {
        eventLog = new MockServerEventLog(CONFIGURATION, new MockServerLogger(CONFIGURATION, AgentRunVerifierProviderTableTest.class), mock(Scheduler.class), false);
        verifier = new AgentRunVerifier(eventLog, CONFIGURATION, new MockServerLogger(CONFIGURATION, AgentRunVerifierProviderTableTest.class));
    }

    @AfterClass
    public static void stopEventLog() {
        eventLog.stop();
    }

    private static final Completion FINAL_TEXT = textCompletion("Booked the Ritz for two nights.");
    private static final Completion FINAL_CANCEL = toolCallCompletion("c3", "cancel", "{\"booking\":\"b1\"}");

    private static final class Scenario {
        final String name;
        final String checks;
        final Completion finalCompletion;
        final Result expected;
        final Kind firstProblem;

        Scenario(String name, String checks, Completion finalCompletion, Result expected, Kind firstProblem) {
            this.name = name;
            this.checks = checks;
            this.finalCompletion = finalCompletion;
            this.expected = expected;
            this.firstProblem = firstProblem;
        }
    }

    private static final List<Scenario> SCENARIOS = Arrays.asList(
        new Scenario("IN_ORDER subsequence", "\"order\":\"IN_ORDER\",\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}},{\"name\":\"book\"}]", FINAL_TEXT, Result.PASS, null),
        new Scenario("IN_ORDER wrong order", "\"order\":\"IN_ORDER\",\"expectedTools\":[{\"name\":\"book\"},{\"name\":\"search\"}]", FINAL_TEXT, Result.FAIL, Kind.WRONG_ORDER),
        new Scenario("IN_ORDER wrong arguments", "\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"London\"}}]", FINAL_TEXT, Result.FAIL, Kind.ARGUMENTS_MISMATCH),
        new Scenario("IN_ORDER missing", "\"expectedTools\":[{\"name\":\"pay\"}]", FINAL_TEXT, Result.FAIL, Kind.MISSING_CALL),
        new Scenario("STRICT exact", "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\",\"arguments\":{\"hotel\":\"Ritz\"}}]", FINAL_TEXT, Result.PASS, null),
        new Scenario("STRICT extra call", "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"}]", FINAL_TEXT, Result.FAIL, Kind.UNEXPECTED_CALL),
        new Scenario("STRICT sees the final response's call", "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]", FINAL_CANCEL, Result.FAIL, Kind.UNEXPECTED_CALL),
        new Scenario("STRICT includes the final response's call", "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"},{\"name\":\"cancel\",\"arguments\":{\"booking\":\"b1\"}}]", FINAL_CANCEL, Result.PASS, null),
        new Scenario("ANY_ORDER counts", "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"book\",\"maxCalls\":1},{\"name\":\"search\"}]", FINAL_TEXT, Result.PASS, null),
        new Scenario("ANY_ORDER too few", "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"search\",\"minCalls\":2}]", FINAL_TEXT, Result.FAIL, Kind.TOO_FEW_CALLS),
        new Scenario("forbidden tool in the final response", "\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]", FINAL_CANCEL, Result.FAIL, Kind.TOO_MANY_CALLS),
        new Scenario("forbidden tool never called", "\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]", FINAL_TEXT, Result.PASS, null),
        new Scenario("maxToolCalls exceeded", "\"maxToolCalls\":1", FINAL_TEXT, Result.FAIL, Kind.TOO_MANY_CALLS),
        new Scenario("maxToolCalls kept", "\"maxToolCalls\":2", FINAL_TEXT, Result.PASS, null)
    );

    @Test
    public void shouldDecideEveryOrderModeOnEveryProviderWholeAndStreamed() {
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (Wire wire : Wire.values()) {
            for (boolean stream : new boolean[]{false, true}) {
                for (Scenario scenario : SCENARIOS) {
                    List<LogEntry> entries = searchThenBook(wire, "run-1", stream, scenario.finalCompletion);
                    AgentRunVerdict verdict = verifier.evaluate(verification(wire.provider.name(), scenario.checks), entries, NO_LOSS, false);
                    String label = wire + (stream ? " streamed" : " whole") + ", " + scenario.name;
                    if (verdict.getResult() != scenario.expected) {
                        failures.add(label + ": expected " + scenario.expected + " but was " + verdict.toJsonString());
                    } else if (scenario.firstProblem != null && (verdict.getProblems().isEmpty() || verdict.getProblems().get(0).getKind() != scenario.firstProblem)) {
                        failures.add(label + ": expected first problem " + scenario.firstProblem + " but was " + verdict.toJsonString());
                    }
                    List<String> expectedCalls = scenario.finalCompletion == FINAL_CANCEL ? Arrays.asList("search", "book", "cancel") : Arrays.asList("search", "book");
                    if (!verdict.getObserved().getToolCalls().equals(expectedCalls) || verdict.getObserved().getModelCalls() != 3) {
                        failures.add(label + ": observed " + verdict.getObserved().getToolCalls() + " in " + verdict.getObserved().getModelCalls() + " model calls");
                    }
                    checked++;
                }
            }
        }
        assertThat(String.join("\n", failures), failures, is(empty()));
        assertThat(checked, is(Wire.values().length * 2 * SCENARIOS.size()));
    }

    @Test
    public void shouldDetectEveryProviderWithAuto() {
        List<String> failures = new ArrayList<>();
        for (Wire wire : Wire.values()) {
            for (boolean stream : new boolean[]{false, true}) {
                AgentRunVerdict verdict = verifier.evaluate(verification("AUTO", "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]"),
                    searchThenBook(wire, "run-1", stream, FINAL_TEXT), NO_LOSS, false);
                if (verdict.getResult() != Result.PASS) {
                    failures.add(wire + (stream ? " streamed" : " whole") + ": " + verdict.toJsonString());
                }
            }
        }
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    @Test
    public void shouldReadAMockedStreamThatLoggedNoReplyAsOneThatSentNothing() {
        // MockServer logs a mocked stream's reply; a mocked stream with none failed before it sent its first byte
        List<String> failures = new ArrayList<>();
        for (Wire wire : Wire.values()) {
            List<LogEntry> entries = searchThenBook(wire, "run-1", true, FINAL_TEXT);
            HttpRequest last = (HttpRequest) entries.get(2).getHttpRequest();
            entries.set(2, streamedByMock(last));
            AgentRunVerdict inOrder = verifier.evaluate(verification(wire.provider.name(), "\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]"), entries, NO_LOSS, false);
            AgentRunVerdict strict = verifier.evaluate(verification(wire.provider.name(), "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]"), entries, NO_LOSS, false);
            AgentRunVerdict forbidden = verifier.evaluate(verification(wire.provider.name(), "\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]"), entries, NO_LOSS, false);
            for (AgentRunVerdict verdict : Arrays.asList(inOrder, strict, forbidden)) {
                if (verdict.getResult() != Result.PASS) {
                    failures.add(wire + ": " + verdict.toJsonString());
                }
            }
        }
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    // usage is read from the whole body, or from the recorded stream's events
    @Test
    public void shouldPriceEveryProviderWholeAndStreamed() {
        List<String> failures = new ArrayList<>();
        for (Wire wire : Wire.values()) {
            Double perCall = LlmPricing.estimateCostUsd(wire.provider, wire.model, 1000, 500);
            for (boolean stream : new boolean[]{false, true}) {
                List<LogEntry> entries = searchThenBook(wire, "run-1", stream, FINAL_TEXT);
                AgentRunVerdict within = verifier.evaluate(verification(wire.provider.name(), "\"maxCostUsd\":1000"), entries, NO_LOSS, false);
                String label = wire + (stream ? " streamed" : " whole");
                if (perCall == null) {
                    if (within.getResult() != Result.INCONCLUSIVE) {
                        failures.add(label + " has no price, so its cost cannot pass: " + within.toJsonString());
                    }
                    continue;
                }
                if (LlmPricing.isApproximateRate(wire.provider, wire.model) || wire.provider == Provider.AZURE_OPENAI) {
                    // an approximate rate, or Azure's unknown deployment type, proves no upper bound, but what it shows still counts as at least that much
                    if (within.getResult() != Result.INCONCLUSIVE || within.getObserved().getCostUsd() != null
                        || Math.abs(within.getObserved().getCostLowUsd().doubleValue() - 3 * perCall) > 1e-9) {
                        failures.add(label + ": an approximate rate must not pass: " + within.toJsonString());
                    }
                    continue;
                }
                if (within.getResult() != Result.PASS || within.getObserved().getCostUsd() == null
                    || Math.abs(within.getObserved().getCostUsd().doubleValue() - 3 * perCall) > 1e-9) {
                    failures.add(label + ": expected PASS costing " + 3 * perCall + " but was " + within.toJsonString());
                }
                if (perCall == 0) {
                    // a local model costs nothing, so no budget can be exceeded
                    continue;
                }
                AgentRunVerdict over = verifier.evaluate(verification(wire.provider.name(), "\"maxCostUsd\":" + (2.5 * perCall)), entries, NO_LOSS, false);
                if (over.getResult() != Result.FAIL || over.getProblems().get(0).getKind() != Kind.OVER_BUDGET) {
                    failures.add(label + ": expected OVER_BUDGET but was " + over.toJsonString());
                }
            }
        }
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    static AgentRunVerification verification(String provider, String checks) {
        return AgentRunVerification.fromJson("{\"provider\":\"" + provider + "\",\"run\":{\"source\":\"header\",\"name\":\"" + AgentRunFixtures.RUN_HEADER + "\",\"value\":\"run-1\"}," + checks + "}");
    }
}
