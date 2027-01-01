package org.mockserver.llm.analysis;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.NumericNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemJson;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The outcome of {@link AgentRunVerifier#verify}. Every text in it has already had recorded credentials masked and
 * been shortened, so it can be returned as it is. Only {@link Result#PASS} is a pass: {@link Result#INCONCLUSIVE}
 * means the recorded evidence cannot prove the checks either way.
 */
public final class AgentRunVerdict {

    public enum Result {
        PASS, FAIL, INCONCLUSIVE
    }

    /**
     * One reason the run did not pass, with the fields of U4's {@link SchemaProblem} that apply.
     */
    public static final class Problem {

        public enum Kind {
            RUN_NOT_FOUND, MISSING_CALL, UNEXPECTED_CALL, WRONG_ORDER, ARGUMENTS_MISMATCH, TOO_FEW_CALLS,
            TOO_MANY_CALLS, OVER_BUDGET, INCOMPLETE_EVIDENCE,
            // verifyStructuredOutput's: a model call's output does not conform to the schema
            NOT_CONFORMING
        }

        private final Kind kind;
        private final String location;
        private final String expected;
        private final String found;
        private final String message;
        private final String hint;
        private final List<SchemaProblem> schemaProblems;

        Problem(Kind kind, String location, String expected, String found, String message, String hint, List<SchemaProblem> schemaProblems) {
            this.kind = kind;
            this.location = location;
            this.expected = expected;
            this.found = found;
            this.message = message;
            this.hint = hint;
            this.schemaProblems = schemaProblems == null ? Collections.emptyList() : Collections.unmodifiableList(schemaProblems);
        }

        public Kind getKind() {
            return kind;
        }

        /**
         * The field of the request the problem is about, such as {@code $.expectedTools[1]}, or null.
         */
        public String getLocation() {
            return location;
        }

        public String getExpected() {
            return expected;
        }

        public String getFound() {
            return found;
        }

        public String getMessage() {
            return message;
        }

        public String getHint() {
            return hint;
        }

        /**
         * Why the arguments failed a JSON Schema, when they did.
         */
        public List<SchemaProblem> getSchemaProblems() {
            return schemaProblems;
        }

        ObjectNode toJson(ObjectMapper objectMapper) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("kind", kind.name());
            putIfNotNull(node, "location", location);
            putIfNotNull(node, "expected", expected);
            putIfNotNull(node, "found", found);
            node.put("message", message);
            putIfNotNull(node, "hint", hint);
            if (!schemaProblems.isEmpty()) {
                // the problems were masked when they were made
                node.set(SchemaProblemJson.FIELD, SchemaProblemJson.toJson(objectMapper, schemaProblems, UnaryOperator.identity()));
            }
            return node;
        }
    }

    /**
     * What the recorded run did.
     */
    public static final class Observed {
        private final int modelCalls;
        private final int toolCallCount;
        private final List<String> toolCalls;
        private final BigDecimal costUsd;
        private final BigDecimal costLowUsd;
        private final String priceSource;
        private final String pricesAsOf;

        Observed(int modelCalls, int toolCallCount, List<String> toolCalls, BigDecimal costLowUsd, BigDecimal costUsd, String priceSource, String pricesAsOf) {
            this.modelCalls = modelCalls;
            this.toolCallCount = toolCallCount;
            this.toolCalls = Collections.unmodifiableList(toolCalls);
            this.costLowUsd = costLowUsd != null ? roundedDown(costLowUsd) : null;
            this.costUsd = costUsd != null ? roundedUp(costUsd) : null;
            this.priceSource = priceSource;
            this.pricesAsOf = pricesAsOf;
        }

        /**
         * The run's generation calls; embeddings, token counts and model listings are not model calls.
         */
        public int getModelCalls() {
            return modelCalls;
        }

        public int getToolCallCount() {
            return toolCallCount;
        }

        /**
         * The names of the first {@value AgentRunVerifier#MAX_LISTED_CALLS} tool calls, in order.
         */
        public List<String> getToolCalls() {
            return toolCalls;
        }

        /**
         * The most the run can have cost, or null when that is not known: a call is unpriced, has no usage, or is
         * billed at rates the price table does not hold, or part of the run may not have been recorded. Rounded up
         * to at least 9 and at most 12 decimal places, with trailing zeros removed, as the JSON shows it: compare it
         * with {@link BigDecimal#compareTo}, and show it with {@link BigDecimal#toPlainString}.
         */
        public BigDecimal getCostUsd() {
            return costUsd;
        }

        /**
         * The least the run cost, from the calls that could be priced; null when none could. Rounded down, as
         * {@link #getCostUsd()} is rounded up.
         */
        public BigDecimal getCostLowUsd() {
            return costLowUsd;
        }

        /**
         * {@code BUILT_IN}, MockServer's built-in table of provider list prices, when a call was priced; else null.
         */
        public String getPriceSource() {
            return priceSource;
        }

        /**
         * The year and month (ISO 8601, such as {@code 2026-10}) of the price table's latest capture; null when no
         * call was priced.
         */
        public String getPricesAsOf() {
            return pricesAsOf;
        }
    }

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();

    private final Result result;
    private final ObjectNode run;
    private final String summary;
    private final Observed observed;
    private final List<Problem> problems;

    AgentRunVerdict(Result result, ObjectNode run, String summary, Observed observed, List<Problem> problems) {
        this.result = result;
        this.run = run;
        this.summary = summary;
        this.observed = observed;
        this.problems = Collections.unmodifiableList(problems);
    }

    public Result getResult() {
        return result;
    }

    public boolean isPassed() {
        return result == Result.PASS;
    }

    /**
     * 202 for a pass and 406 otherwise, as {@code /mockserver/verify}: an inconclusive run is never reported as a pass.
     */
    public int httpStatusCode() {
        return isPassed() ? 202 : 406;
    }

    public String getSummary() {
        return summary;
    }

    public Observed getObserved() {
        return observed;
    }

    /**
     * At most {@value AgentRunVerifier#MAX_PROBLEMS}; the summary says when there were more.
     */
    public List<Problem> getProblems() {
        return problems;
    }

    public ObjectNode toJson(ObjectMapper objectMapper) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("result", result.name());
        node.put("passed", isPassed());
        if (run != null) {
            node.set("run", run.deepCopy());
        }
        node.put("summary", summary);
        node.put("text", text(result, summary, problems));
        ObjectNode observedNode = node.putObject("observed");
        observedNode.put("modelCalls", observed.modelCalls);
        observedNode.put("toolCallCount", observed.toolCallCount);
        ArrayNode toolCalls = observedNode.putArray("toolCalls");
        observed.toolCalls.forEach(toolCalls::add);
        if (observed.costUsd != null) {
            observedNode.set("costUsd", new PlainDecimalNode(observed.costUsd));
        }
        if (observed.costLowUsd != null) {
            observedNode.set("costLowUsd", new PlainDecimalNode(observed.costLowUsd));
        }
        if (observed.priceSource != null) {
            observedNode.put("priceSource", observed.priceSource);
            observedNode.put("pricesAsOf", observed.pricesAsOf);
        }
        ArrayNode problemsNode = node.putArray("problems");
        for (Problem problem : problems) {
            problemsNode.add(problem.toJson(objectMapper));
        }
        return node;
    }

    /**
     * A cost as a plain decimal JSON number, the most rounded up and the least down, as {@code observed} shows one.
     */
    static JsonNode plainCost(BigDecimal costUsd, boolean most) {
        return new PlainDecimalNode(most ? roundedUp(costUsd) : roundedDown(costUsd));
    }

    /** The most problems {@link #text} lists, and the most characters it holds. */
    static final int MAX_TEXT_PROBLEMS = 10;
    static final int MAX_TEXT_CHARACTERS = 2_000;

    /**
     * A short explanation of a check's result for a failing test's message: the result and summary, then a line per
     * problem with what was expected and found and how to fix it. Built from values already masked and shortened.
     */
    static String text(Result result, String summary, List<Problem> problems) {
        // the summary of an undecided check already starts "inconclusive: "; the result is said once
        String prefix = result.name().toLowerCase(java.util.Locale.ROOT) + ": ";
        String said = summary != null && summary.regionMatches(true, 0, prefix, 0, prefix.length()) ? summary.substring(prefix.length()) : summary;
        StringBuilder text = new StringBuilder(result.name()).append(": ").append(said);
        int listed = 0;
        for (Problem problem : problems) {
            if (listed == MAX_TEXT_PROBLEMS) {
                break;
            }
            StringBuilder line = new StringBuilder("\n- ").append(problem.getMessage());
            if (problem.getExpected() != null || problem.getFound() != null) {
                line.append(" (expected ").append(problem.getExpected() != null ? problem.getExpected() : "-")
                    .append(", found ").append(problem.getFound() != null ? problem.getFound() : "-").append(")");
            }
            if (problem.getHint() != null) {
                line.append(". Fix: ").append(problem.getHint());
            }
            if (text.length() + line.length() > MAX_TEXT_CHARACTERS - 40) {
                break;
            }
            text.append(line);
            listed++;
        }
        if (listed < problems.size()) {
            int more = problems.size() - listed;
            text.append("\n(and ").append(more).append(more == 1 ? " more problem)" : " more problems)");
        }
        return text.length() > MAX_TEXT_CHARACTERS ? text.substring(0, MAX_TEXT_CHARACTERS - 3) + "..." : text.toString();
    }

    public String toJsonString() {
        try {
            return OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(toJson(OBJECT_MAPPER));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not write the agent run verdict as JSON", e);
        }
    }

    @Override
    public String toString() {
        return toJsonString();
    }

    // the most is rounded up and the least down, so neither is shown past what it was
    static BigDecimal roundedUp(BigDecimal costUsd) {
        return normalised(costUsd.setScale(Math.max(9, Math.min(costUsd.scale(), 12)), RoundingMode.CEILING));
    }

    static BigDecimal roundedDown(BigDecimal costUsd) {
        return normalised(costUsd.setScale(Math.max(9, Math.min(costUsd.scale(), 12)), RoundingMode.FLOOR));
    }

    private static BigDecimal normalised(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    /**
     * A cost as the JSON shows it.
     */
    static String formatCost(BigDecimal costUsd, boolean most) {
        return plain(most ? roundedUp(costUsd) : roundedDown(costUsd));
    }

    /**
     * A cost within the budget, with enough decimal places that it does not read as more than the budget.
     */
    static String formatCostWithin(BigDecimal costUsd, BigDecimal budgetUsd) {
        int scale = Math.max(Math.max(6, Math.min(costUsd.scale(), 12)), budgetUsd.stripTrailingZeros().scale());
        return plain(costUsd.setScale(scale, RoundingMode.CEILING));
    }

    /**
     * A budget as it was given.
     */
    static String formatBudget(BigDecimal budgetUsd) {
        return plain(budgetUsd);
    }

    /**
     * A cost over the budget, with enough decimal places that it reads as more than the budget.
     */
    static String formatCostAbove(BigDecimal costUsd, BigDecimal budgetUsd) {
        for (int scale = 6; scale <= 15; scale++) {
            BigDecimal cost = costUsd.setScale(scale, RoundingMode.FLOOR);
            if (cost.compareTo(budgetUsd) > 0) {
                return plain(cost);
            }
        }
        return plain(costUsd);
    }

    private static String plain(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.signum() == 0 ? "0" : stripped.toPlainString();
    }

    // a decimal written in plain notation (0.0000001, not 1E-7), whatever the writer's settings
    static final class PlainDecimalNode extends NumericNode {
        private final DecimalNode value;

        PlainDecimalNode(BigDecimal value) {
            this.value = DecimalNode.valueOf(value);
        }

        @Override
        public void serialize(JsonGenerator generator, SerializerProvider provider) throws IOException {
            generator.writeNumber(value.decimalValue().toPlainString());
        }

        @Override
        public String asText() {
            return value.decimalValue().toPlainString();
        }

        @Override
        public JsonToken asToken() {
            return value.asToken();
        }

        @Override
        public JsonParser.NumberType numberType() {
            return value.numberType();
        }

        @Override
        public Number numberValue() {
            return value.numberValue();
        }

        @Override
        public int intValue() {
            return value.intValue();
        }

        @Override
        public long longValue() {
            return value.longValue();
        }

        @Override
        public double doubleValue() {
            return value.doubleValue();
        }

        @Override
        public BigDecimal decimalValue() {
            return value.decimalValue();
        }

        @Override
        public BigInteger bigIntegerValue() {
            return value.bigIntegerValue();
        }

        @Override
        public boolean canConvertToInt() {
            return value.canConvertToInt();
        }

        @Override
        public boolean canConvertToLong() {
            return value.canConvertToLong();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof PlainDecimalNode && value.equals(((PlainDecimalNode) other).value);
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }
    }

    private static void putIfNotNull(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }
}
