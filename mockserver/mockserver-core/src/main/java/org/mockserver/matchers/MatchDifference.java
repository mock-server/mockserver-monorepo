package org.mockserver.matchers;

import com.google.common.collect.Maps;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.RequestDefinition;
import org.mockserver.validator.BoundedValidationErrors;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.formatting.StringFormatter.formatLogMessage;
import static org.slf4j.event.Level.TRACE;

public class MatchDifference {

    public enum Field {
        METHOD("method"),
        PATH("path"),
        PATH_PARAMETERS("pathParameters"),
        QUERY_PARAMETERS("queryParameters"),
        COOKIES("cookies"),
        HEADERS("headers"),
        BODY("body"),
        SECURE("secure"),
        PROTOCOL("protocol"),
        CLIENT_CERTIFICATE("clientCertificate"),
        JWT("jwt"),
        KEEP_ALIVE("keep-alive"),
        OPERATION("operation"),
        OPENAPI("openapi"),
        DNS_NAME("dnsName"),
        DNS_TYPE("dnsType"),
        DNS_CLASS("dnsClass"),
        BINARY_BODY("binaryBody"),
        CLIENT_IP("clientIp");

        private final String name;

        Field(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }
    }

    private static final Object[] EMPTY_ARGUMENTS = new Object[0];

    private final boolean detailedMatchFailures;
    private final RequestDefinition httpRequest;
    // Lazily allocated on the first recorded difference. A MatchDifference is request- /
    // evaluation-scoped and single-threaded (see the suppressMatchResultLogging note below),
    // so a plain HashMap is sufficient — no ConcurrentHashMap is required. When no difference
    // is recorded (the common case, and always when detailedMatchFailures is off) this stays
    // null and no map is allocated. All read paths below tolerate a null map.
    //
    // Each recorded difference is held as a LazyMessage: the human-readable diff string is the
    // #1/#2 allocation source under sustained load (StringFormatter.indentAndToString /
    // formatLogMessage), yet it is only ever consumed if someone later reads the differences.
    // So the expensive indentation/assembly is deferred to first read (and cached), while the
    // arguments are snapshotted to their string form NOW, at comparison time, so a later read
    // reports what the fields said when they were compared — not any post-comparison mutation
    // of the request/response models. The map KEYS remain populated eagerly so the field-count
    // reads (getAllDifferences().size(), containsKey) stay cheap and force no formatting.
    private Map<Field, List<LazyMessage>> differences;
    private Field fieldName;
    // When true, a matcher computing differences against this context must NOT emit
    // EXPECTATION_MATCHED / EXPECTATION_NOT_MATCHED events to the event log. Read-only
    // diagnostics (explainUnmatched, debugMismatch) re-run real matchers purely to
    // collect field differences and must not pollute the very log they inspect — those
    // entries also lack a request correlationId, so they cannot be grouped in the dashboard
    // and would saturate its bounded log window. This flag is request-scoped (a fresh
    // MatchDifference per evaluation), so it is thread-safe unlike toggling the matcher.
    private boolean suppressMatchResultLogging;
    // Null (no limit) unless the serving scan runs under maxLoggedMatchFailures; shared by the scan's contexts.
    private NotMatchedLogBudget notMatchedLogBudget;
    // When true, a matcher must evaluate EVERY field rather than returning on the first
    // non-matching one, so that this context ends up holding the complete set of differing
    // fields. Diagnostics that rank expectations by how close they were (debugMismatch)
    // cannot do so otherwise: fail-fast stops at the first difference, so every mismatched
    // expectation records exactly one differing field and they all tie. Like
    // suppressMatchResultLogging this is request-scoped (a fresh MatchDifference per
    // evaluation), so it is thread-safe — unlike toggling the matcher's failFast
    // configuration, which is global and would change production matching for concurrent
    // requests. The final match result is unaffected: it is
    // applyNotOperators(failures == 0, ...) computed once all fields are evaluated, which
    // is the same verdict the short-circuit reaches by a shorter route.
    private static final byte COLLECT_ALL_DIFFERENCES = 1;
    // Set only where the whole difference text is shown; see listEveryError().
    private static final byte LIST_EVERY_ERROR = 2;
    // one byte for both, so a context is no larger than with collectAllDifferences alone (DataPlaneHooksAbsentCostTest)
    private byte evaluationOptions;
    // Set when an HttpRequestPropertiesMatcher returned non-match from its METHOD or PATH fail-fast
    // check. A composite matcher sharing this context may evaluate more after that (see the javadoc).
    private boolean decidedByMethodOrPath;
    // No field holds schema problems: each is kept on the difference it explains (SchemaMessage), so a
    // context that records none is no larger than before.

    public MatchDifference(boolean detailedMatchFailures, RequestDefinition httpRequest) {
        this.detailedMatchFailures = detailedMatchFailures;
        this.httpRequest = httpRequest;
    }

    /**
     * Mark this difference context as diagnostic-only: matchers must compute differences without
     * logging EXPECTATION_MATCHED / EXPECTATION_NOT_MATCHED events. Used by read-only endpoints
     * (explainUnmatched, debugMismatch) so they do not write side-effect entries into the event log.
     */
    public MatchDifference suppressMatchResultLogging() {
        this.suppressMatchResultLogging = true;
        return this;
    }

    public boolean isSuppressMatchResultLogging() {
        return suppressMatchResultLogging;
    }

    /**
     * True for a read-only diagnostic evaluation whose recorded differences will be read: detailed differences with
     * match logging suppressed. The closest-match search after an unmatched request makes such contexts too, so this
     * does not mean the whole difference text is shown; see {@link #listsEveryError()}.
     */
    public boolean isDiagnosticOnly() {
        return suppressMatchResultLogging && detailedMatchFailures;
    }

    /**
     * Ask a matcher whose check stops at a value's first error to list every error too. Listing costs a second
     * check, so set it only where the whole difference text is shown, such as explain, debugMismatch or the
     * closest-match diff log, never for a field count, the differing fields' names or the closest-match hint header.
     */
    public MatchDifference listEveryError() {
        this.evaluationOptions |= LIST_EVERY_ERROR;
        return this;
    }

    /**
     * True when this context keeps detailed differences and asked, with {@link #listEveryError()}, for every error.
     */
    public boolean listsEveryError() {
        return (evaluationOptions & LIST_EVERY_ERROR) != 0 && detailedMatchFailures;
    }

    /**
     * True when a validation failure recorded now would keep its text, so a matcher can skip listing errors that
     * would only be replaced by a line saying they were not shown.
     */
    boolean hasValidationTextLeft() {
        BoundedValidationErrors.Budget budget = createdValidationTextBudget();
        return budget == null || budget.keeps(0);
    }

    /**
     * Share the request's {@code maxLoggedMatchFailures} budget (null for no limit). A matcher writes its
     * EXPECTATION_NOT_MATCHED entry, and builds its "because" text, only while the budget has room, and records each
     * entry it writes or withholds; EXPECTATION_MATCHED and the recorded differences are unaffected.
     */
    public MatchDifference withNotMatchedLogBudget(NotMatchedLogBudget notMatchedLogBudget) {
        this.notMatchedLogBudget = notMatchedLogBudget;
        return this;
    }

    public NotMatchedLogBudget getNotMatchedLogBudget() {
        return notMatchedLogBudget;
    }

    /**
     * True when a matcher may write an EXPECTATION_NOT_MATCHED entry for this evaluation: logging is not
     * suppressed and the budget, if any, has room.
     */
    public boolean mayWriteNotMatchedEntry() {
        return !suppressMatchResultLogging && (notMatchedLogBudget == null || notMatchedLogBudget.hasRoom());
    }

    /**
     * Called by a matcher as it writes an EXPECTATION_NOT_MATCHED entry.
     */
    public void notMatchedEntryWritten() {
        if (notMatchedLogBudget != null) {
            notMatchedLogBudget.written();
        }
    }

    /**
     * Called by a matcher that would have written an EXPECTATION_NOT_MATCHED entry but the budget was used up.
     */
    public void notMatchedEntryWithheld() {
        if (notMatchedLogBudget != null) {
            notMatchedLogBudget.withheld();
        }
    }

    /**
     * Ask matchers to evaluate every field instead of stopping at the first non-matching one, so
     * this context collects the complete set of differing fields.
     * <p>
     * Only for read-only diagnostics that need to know <em>how much</em> of a request matched
     * (notably {@code debugMismatch}, which ranks expectations by closeness). It is scoped to this
     * one evaluation and never touches the shared matcher configuration, so it cannot slow or alter
     * matching for any other request.
     */
    public MatchDifference collectAllDifferences() {
        this.evaluationOptions |= COLLECT_ALL_DIFFERENCES;
        return this;
    }

    public boolean isCollectAllDifferences() {
        return (evaluationOptions & COLLECT_ALL_DIFFERENCES) != 0;
    }

    /**
     * The limit on validation text this context shares, or null for none: the serving scan's, through its
     * {@link NotMatchedLogBudget}, unless a subclass keeps its own.
     */
    BoundedValidationErrors.Budget validationTextBudget() {
        return notMatchedLogBudget != null ? notMatchedLogBudget.validationText() : null;
    }

    /**
     * Records that a value failed validation: {@code messageFormat} with {@code expected}, {@code found} and
     * {@code report} while this context's limit on validation text (or, when it has none, {@code otherwise}) has
     * characters left for all three. Once it has none, the current field's first such failure records only that
     * its errors were not shown, and later failures of the field record nothing; the field still differs.
     */
    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addValidationFailure(MockServerLogger mockServerLogger, BoundedValidationErrors.Budget otherwise, String messageFormat, String expected, String found, String report) {
        return addValidationFailure(mockServerLogger, otherwise, messageFormat, expected, found, report, null);
    }

    /**
     * As {@link #addValidationFailure(MockServerLogger, BoundedValidationErrors.Budget, String, String, String, String)},
     * with {@code problem}, when not null, explaining the difference for {@link #getSchemaProblems}.
     */
    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addValidationFailure(MockServerLogger mockServerLogger, BoundedValidationErrors.Budget otherwise, String messageFormat, String expected, String found, String report, SchemaProblem problem) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        BoundedValidationErrors.Budget budget = validationTextBudget();
        if (budget == null) {
            budget = otherwise;
        }
        if (budget == null || budget.keeps(length(expected) + length(found) + length(report))) {
            return problem == null
                ? addDifference(mockServerLogger, messageFormat, expected, found, report)
                : addSchemaDifference(mockServerLogger, null, Collections.singletonList(problem), messageFormat, expected, found, report);
        }
        if (budget.firstNotShownIn(this, fieldName)) {
            return addDifference(mockServerLogger, "validation failed:{}", (Object) budget.notShown(report));
        }
        return this;
    }

    /**
     * Records that a value failed a schema: {@code messageFormat} with {@code report}'s text and {@code schema}, as
     * {@link #addValidationFailure} records them, and the report's problems for {@link #getSchemaProblems}.
     */
    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addSchemaFailure(MockServerLogger mockServerLogger, String messageFormat, SchemaProblemReport report, String schema) {
        return addSchemaFailure(mockServerLogger, null, messageFormat, report, schema);
    }

    /**
     * As {@link #addSchemaFailure(MockServerLogger, String, SchemaProblemReport, String)}, limited by {@code otherwise}
     * when this context has no limit on validation text of its own, as {@link #addValidationFailure} is.
     */
    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addSchemaFailure(MockServerLogger mockServerLogger, BoundedValidationErrors.Budget otherwise, String messageFormat, SchemaProblemReport report, String schema) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        String text = report.text();
        BoundedValidationErrors.Budget budget = validationTextBudget();
        if (budget == null) {
            budget = otherwise;
        }
        if (budget == null || budget.keeps(length(text) + length(schema))) {
            Object[] arguments = {text, schema};
            logDifference(mockServerLogger, null, messageFormat, arguments);
            if (detailedMatchFailures && isNotBlank(messageFormat) && fieldName != null) {
                record(fieldName, report.getProblems().isEmpty() ? new LazyMessage(messageFormat, arguments) : new ReportMessage(report, messageFormat, arguments));
            }
            return this;
        }
        if (budget.firstNotShownIn(this, fieldName)) {
            return addDifference(mockServerLogger, "validation failed:{}", (Object) budget.notShown(text));
        }
        return this;
    }

    /**
     * Records that checking a value against {@code schema} failed without deciding, because of {@code undecided}.
     */
    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addSchemaUndecided(MockServerLogger mockServerLogger, Throwable throwable, String messageFormat, SchemaProblem undecided, String schema) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        Object[] arguments = {undecided.line(), schema};
        logDifference(mockServerLogger, throwable, messageFormat, arguments);
        if (detailedMatchFailures && isNotBlank(messageFormat) && fieldName != null) {
            record(fieldName, new LineMessage(Collections.singletonList(undecided), messageFormat, arguments));
        }
        return this;
    }

    /**
     * Records a difference, as {@link #addDifference(MockServerLogger, Throwable, String, Object...)} does, that
     * {@code problem} explains, so {@link #getSchemaProblems} returns it; for a matcher with its own difference text.
     */
    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addSchemaDifference(MockServerLogger mockServerLogger, Throwable throwable, SchemaProblem problem, String messageFormat, Object... arguments) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        return addSchemaDifference(mockServerLogger, throwable, Collections.singletonList(problem), messageFormat, arguments);
    }

    private MatchDifference addSchemaDifference(MockServerLogger mockServerLogger, Throwable throwable, List<SchemaProblem> problems, String messageFormat, Object... arguments) {
        logDifference(mockServerLogger, throwable, messageFormat, arguments);
        if (detailedMatchFailures && isNotBlank(messageFormat) && fieldName != null) {
            record(fieldName, problems.isEmpty() ? new LazyMessage(messageFormat, arguments) : new SchemaMessage(problems, messageFormat, arguments));
        }
        return this;
    }

    /**
     * True when a difference recorded now is kept or logged, so a matcher can skip building one otherwise.
     */
    public boolean recordsDifferences(MockServerLogger mockServerLogger) {
        return !recordsNothing(mockServerLogger);
    }

    /**
     * True when this context keeps the schema problems recorded with its differences.
     */
    public boolean keepsSchemaProblems() {
        return detailedMatchFailures;
    }

    /**
     * The schema problems explaining {@code field}'s differences, at most {@link SchemaProblemReport#MAX_PROBLEMS_SHOWN};
     * empty unless this context keeps detailed differences.
     */
    public List<SchemaProblem> getSchemaProblems(Field field) {
        List<LazyMessage> messages = differences == null ? null : differences.get(field);
        if (messages == null) {
            return Collections.emptyList();
        }
        List<SchemaProblem> problems = null;
        for (LazyMessage message : messages) {
            for (SchemaProblem problem : message.schemaProblems()) {
                if (problems == null) {
                    problems = new ArrayList<>();
                }
                if (problems.size() >= SchemaProblemReport.MAX_PROBLEMS_SHOWN) {
                    return Collections.unmodifiableList(problems);
                }
                problems.add(problem);
            }
        }
        return problems == null ? Collections.emptyList() : Collections.unmodifiableList(problems);
    }

    /**
     * Whether a validation failure recorded now would keep any of the validator's text: false when this context
     * records nothing, or when its limit on validation text is used up and the current field already says so, so a
     * matcher can check validity without building a report.
     */
    public boolean recordsValidationText(MockServerLogger mockServerLogger) {
        if (recordsNothing(mockServerLogger)) {
            return false;
        }
        BoundedValidationErrors.Budget budget = createdValidationTextBudget();
        return budget == null || !budget.isNotShownIn(this, fieldName);
    }

    /**
     * True when this context has a limit on validation text of its own or from its scan.
     */
    boolean hasValidationTextBudget() {
        return notMatchedLogBudget != null;
    }

    /**
     * As {@link #validationTextBudget}, but null rather than created when nothing has needed it yet.
     */
    BoundedValidationErrors.Budget createdValidationTextBudget() {
        return notMatchedLogBudget != null ? notMatchedLogBudget.createdValidationText() : null;
    }

    private static long length(String text) {
        return text == null ? 0 : text.length();
    }

    /**
     * A context for a nested match whose differences are merged into this one, sharing this one's budgets.
     */
    public MatchDifference nestedContext(boolean detailedMatchFailures, RequestDefinition httpRequest) {
        return inheritingListing(new MatchDifference(detailedMatchFailures, httpRequest).withNotMatchedLogBudget(notMatchedLogBudget));
    }

    /**
     * {@code nested}, listing every error when this context does.
     */
    MatchDifference inheritingListing(MatchDifference nested) {
        nested.evaluationOptions |= (byte) (evaluationOptions & LIST_EVERY_ERROR);
        return nested;
    }

    void decidedByMethodOrPath() {
        this.decidedByMethodOrPath = true;
    }

    /**
     * True when an {@link HttpRequestPropertiesMatcher} evaluated with this context stopped at a failed METHOD
     * or PATH check (fail-fast). Only when that matcher evaluated the context alone do the outcome and the
     * recorded differences depend on nothing but the request's method and path: a composite matcher that
     * passes the same context to several children, such as {@link ConditionalRequestMatcher}'s guard and
     * branches, can set this and then record differences carrying other request values.
     */
    public boolean isDecidedByMethodOrPath() {
        return decidedByMethodOrPath;
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, Throwable throwable, String messageFormat, Object... arguments) {
        logDifference(mockServerLogger, throwable, messageFormat, arguments);
        return addDifference(messageFormat, arguments);
    }

    private void logDifference(MockServerLogger mockServerLogger, Throwable throwable, String messageFormat, Object[] arguments) {
        if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(TRACE)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(TRACE)
                    .setHttpRequest(httpRequest)
                    .setCorrelationId(httpRequest.getLogCorrelationId())
                    .setMessageFormat(messageFormat)
                    .setArguments(arguments)
                    .setThrowable(throwable)
            );
        }
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, String messageFormat, Object... arguments) {
        return addDifference(mockServerLogger, (Throwable) null, messageFormat, arguments);
    }

    // Fixed-arity overloads for the common matcher call sites. The varargs forms above build their
    // Object[] at the call site — before any guard — so the array is allocated per candidate per
    // failed field and then discarded whenever nothing consumes it. These overloads consult
    // recordsNothing first and only build the array (delegating to the varargs form, whose behaviour
    // is unchanged) when a difference will actually be logged or retained. The rendered text is
    // identical: the delegate receives the same arguments in the same order.
    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, String messageFormat) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        return addDifference(mockServerLogger, messageFormat, EMPTY_ARGUMENTS);
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, String messageFormat, Object argumentOne, Object argumentTwo) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        return addDifference(mockServerLogger, messageFormat, new Object[]{argumentOne, argumentTwo});
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, String messageFormat, Object argumentOne, Object argumentTwo, Object argumentThree) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        return addDifference(mockServerLogger, messageFormat, new Object[]{argumentOne, argumentTwo, argumentThree});
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, String messageFormat, Object argumentOne, Object argumentTwo, Object argumentThree, Object argumentFour) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        return addDifference(mockServerLogger, messageFormat, new Object[]{argumentOne, argumentTwo, argumentThree, argumentFour});
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, Throwable throwable, String messageFormat) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        return addDifference(mockServerLogger, throwable, messageFormat, EMPTY_ARGUMENTS);
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(MockServerLogger mockServerLogger, Throwable throwable, String messageFormat, Object argumentOne, Object argumentTwo, Object argumentThree) {
        if (recordsNothing(mockServerLogger)) {
            return this;
        }
        return addDifference(mockServerLogger, throwable, messageFormat, new Object[]{argumentOne, argumentTwo, argumentThree});
    }

    // A fixed-arity call records nothing when neither TRACE logging (which would emit the diff as a
    // log event) nor detailedMatchFailures (which would retain it for explainUnmatched) is active,
    // so no Object[] need be built. This is exactly the pair of consumption conditions the varargs
    // forms already gate their two uses on, so early-returning here changes no observable output.
    private boolean recordsNothing(MockServerLogger mockServerLogger) {
        return !detailedMatchFailures
            && (mockServerLogger == null || !mockServerLogger.isEnabledForInstance(TRACE));
    }

    public MatchDifference addDifference(Field fieldName, String messageFormat, Object... arguments) {
        if (detailedMatchFailures) {
            if (isNotBlank(messageFormat) && arguments != null && fieldName != null) {
                record(fieldName, new LazyMessage(messageFormat, arguments));
            }
        }
        return this;
    }

    private void record(Field field, LazyMessage message) {
        if (this.differences == null) {
            this.differences = new HashMap<>();
        }
        this.differences.computeIfAbsent(field, key -> new ArrayList<>()).add(message);
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifference addDifference(String messageFormat, Object... arguments) {
        return addDifference(fieldName, messageFormat, arguments);
    }

    /**
     * How a schema problem found while matching under {@code context} shows a value of the request: masked first,
     * where {@code redactSecretsInLog} is on and it holds one of the request's credentials, then escaped.
     */
    static java.util.function.UnaryOperator<String> foundValues(org.mockserver.logging.MockServerLogger mockServerLogger, MatchDifference context) {
        if (context == null || context.getHttpRequest() == null) {
            return org.mockserver.validator.SchemaProblems.SHOW_VALUES;
        }
        return org.mockserver.log.model.LogEntry.foundValueRedactor(mockServerLogger == null ? null : mockServerLogger.getConfiguration(), context.getHttpRequest());
    }

    public RequestDefinition getHttpRequest() {
        return httpRequest;
    }

    public String getLogCorrelationId() {
        return httpRequest.getLogCorrelationId();
    }

    @SuppressWarnings("UnusedReturnValue")
    protected MatchDifference currentField(Field fieldName) {
        this.fieldName = fieldName;
        return this;
    }

    /**
     * The field being compared, or null.
     */
    public Field getCurrentField() {
        return fieldName;
    }

    public List<String> getDifferences(Field fieldName) {
        // Preserve the prior contract: a missing field returns null (the lazy map being
        // unallocated is equivalent to the field being absent). The returned list formats
        // each entry on access (and caches it), so a caller that only checks isEmpty()/size()
        // forces no formatting; iterating it (e.g. joining for the "because" log) does.
        if (this.differences == null) {
            return null;
        }
        List<LazyMessage> messages = this.differences.get(fieldName);
        return messages == null ? null : new LazyStringList(messages);
    }

    public Map<Field, List<String>> getAllDifferences() {
        // Must return empty (never null) when nothing was recorded. A live view over the
        // lazy map: size()/keySet()/containsKey() delegate to the backing map (cheap — the
        // per-candidate closest-match diagnostic only reads size()), while iterating an
        // entry's values formats them lazily.
        return this.differences == null
            ? Collections.emptyMap()
            : Maps.transformValues(this.differences, LazyStringList::new);
    }

    public void addDifferences(Map<Field, List<String>> differences) {
        if (differences == null || differences.isEmpty()) {
            return;
        }
        if (this.differences == null) {
            this.differences = new HashMap<>();
        }
        for (Field field : differences.keySet()) {
            List<LazyMessage> target = this.differences.computeIfAbsent(field, key -> new ArrayList<>());
            List<String> incoming = differences.get(field);
            if (incoming instanceof LazyStringList) {
                // another context's view: share its messages, so their schema problems come too
                target.addAll(((LazyStringList) incoming).backing);
                continue;
            }
            for (String difference : incoming) {
                target.add(new LazyMessage(difference));
            }
        }
    }

    /**
     * How a report shows the values in differences a match recorded; see {@link #shown}.
     */
    public interface ShownValues {

        /**
         * {@code text}, a value or reason a difference of {@code field} prints, as it may be shown.
         */
        String text(Field field, String text);

        /**
         * {@code schema}, the schema a schema difference of {@code field} repeats, as it may be shown.
         */
        String schema(Field field, String schema);

        /**
         * {@code problems}, one schema check's problems for {@code field}, as they may be shown: one for each, in order.
         */
        List<SchemaProblem> problems(Field field, List<SchemaProblem> problems);
    }

    /**
     * {@code differences}, as a match recorded them, with each value they print passed through {@code shown}; reasons,
     * schema problems and their counts stay those of the match, and a schema failure's text is built again from its
     * shown problems. Formats every difference, so only for a report that shows them.
     */
    public static Map<Field, List<String>> shown(Map<Field, List<String>> differences, ShownValues shown) {
        if (differences == null || differences.isEmpty()) {
            return differences;
        }
        Map<Field, List<String>> result = new java.util.EnumMap<>(Field.class);
        for (Map.Entry<Field, List<String>> entry : differences.entrySet()) {
            result.put(entry.getKey(), shown(entry.getKey(), entry.getValue(), shown));
        }
        return result;
    }

    /**
     * As {@link #shown(Map, ShownValues)}, for the differences of one field.
     */
    public static List<String> shown(Field field, List<String> differences, ShownValues shown) {
        List<LazyMessage> messages = new ArrayList<>(differences.size());
        if (differences instanceof LazyStringList) {
            for (LazyMessage message : ((LazyStringList) differences).backing) {
                messages.add(message.shown(field, shown));
            }
        } else {
            for (String difference : differences) {
                messages.add(new LazyMessage(shown.text(field, difference)));
            }
        }
        return new LazyStringList(messages);
    }

    /**
     * A recorded difference whose human-readable string is formatted lazily on first read and
     * then cached. The arguments are captured as strings at construction time (comparison time)
     * so the deferred format is byte-identical to the previous eager
     * {@code formatLogMessage(1, messageFormat, arguments)} and cannot be corrupted by a later
     * mutation of the argument objects.
     */
    private static class LazyMessage {
        // When messageFormat is null the difference was supplied already-formatted (see the
        // String constructor) and 'formatted' holds it directly.
        //
        // Not thread-safe by design: a MatchDifference and its LazyMessages are single-threaded,
        // request-scoped objects (see the class-level note), so 'formatted' is cached without a
        // volatile/lock. Even a benign race would only recompute the same deterministic string.
        final String messageFormat;
        final String[] arguments;
        private String formatted;

        private LazyMessage(String messageFormat, Object... arguments) {
            this.messageFormat = messageFormat;
            this.arguments = new String[arguments.length];
            for (int i = 0; i < arguments.length; i++) {
                // Snapshot NOW: String.valueOf is exactly what indentAndToString applies to each
                // argument FIRST (before any indentation), so a pre-stringified String passes
                // through it unchanged and get() reproduces byte-identical output to the old eager
                // formatLogMessage(1, messageFormat, arguments). This identity holds only while
                // indentAndToString stringifies via String.valueOf before any other transform — if
                // that ordering changes, revisit this snapshot.
                this.arguments[i] = String.valueOf(arguments[i]);
            }
        }

        private LazyMessage(String alreadyFormatted) {
            this.messageFormat = null;
            this.arguments = null;
            this.formatted = alreadyFormatted;
        }

        private String get() {
            if (formatted == null) {
                formatted = formatLogMessage(1, messageFormat, (Object[]) arguments);
            }
            return formatted;
        }

        List<SchemaProblem> schemaProblems() {
            return Collections.emptyList();
        }

        LazyMessage shown(Field field, ShownValues shown) {
            if (messageFormat == null) {
                return new LazyMessage(shown.text(field, formatted));
            }
            return new LazyMessage(shown.text(field, messageFormat), (Object[]) shownArguments(field, shown, -1));
        }

        String[] shownArguments(Field field, ShownValues shown, int schemaArgument) {
            String[] values = new String[arguments.length];
            for (int i = 0; i < arguments.length; i++) {
                values[i] = i == schemaArgument ? shown.schema(field, arguments[i]) : shown.text(field, arguments[i]);
            }
            return values;
        }
    }

    /**
     * A difference explained by schema problems, with the matcher's own text; a subclass so other differences carry
     * no extra field.
     */
    private static class SchemaMessage extends LazyMessage {
        final List<SchemaProblem> problems;

        private SchemaMessage(List<SchemaProblem> problems, String messageFormat, Object... arguments) {
            super(messageFormat, arguments);
            this.problems = problems;
        }

        @Override
        List<SchemaProblem> schemaProblems() {
            return problems;
        }

        @Override
        LazyMessage shown(Field field, ShownValues shown) {
            return new SchemaMessage(shown.problems(field, problems), shown.text(field, messageFormat), (Object[]) shownArguments(field, shown, -1));
        }
    }

    /**
     * A schema failure whose first argument is its report's text and whose second is the schema, so a report that
     * masks values builds the text again from the masked problems, keeping the report's counts.
     */
    private static final class ReportMessage extends SchemaMessage {
        private final SchemaProblemReport report;

        private ReportMessage(SchemaProblemReport report, String messageFormat, Object... arguments) {
            super(report.getProblems(), messageFormat, arguments);
            this.report = report;
        }

        @Override
        LazyMessage shown(Field field, ShownValues shown) {
            List<SchemaProblem> shownProblems = shown.problems(field, problems);
            java.util.IdentityHashMap<SchemaProblem, SchemaProblem> byProblem = new java.util.IdentityHashMap<>();
            for (int i = 0; i < problems.size(); i++) {
                byProblem.put(problems.get(i), shownProblems.get(i));
            }
            SchemaProblemReport shownReport = report.map(byProblem::get);
            String[] values = shownArguments(field, shown, 1);
            values[0] = shownReport.text();
            return new ReportMessage(shownReport, messageFormat, (Object[]) values);
        }
    }

    /**
     * A check that could not decide, whose first argument is its one problem's line and whose second is the schema.
     */
    private static final class LineMessage extends SchemaMessage {

        private LineMessage(List<SchemaProblem> problems, String messageFormat, Object... arguments) {
            super(problems, messageFormat, arguments);
        }

        @Override
        LazyMessage shown(Field field, ShownValues shown) {
            List<SchemaProblem> shownProblems = shown.problems(field, problems);
            String[] values = shownArguments(field, shown, 1);
            values[0] = shownProblems.get(0).line();
            return new LineMessage(shownProblems, messageFormat, (Object[]) values);
        }
    }

    /**
     * A {@code List<String>} view over the recorded {@link LazyMessage}s for one field. size()
     * and isEmpty() are cheap (no formatting); element access formats (and caches) that entry.
     */
    private static final class LazyStringList extends AbstractList<String> {
        private final List<LazyMessage> backing;

        private LazyStringList(List<LazyMessage> backing) {
            this.backing = backing;
        }

        @Override
        public String get(int index) {
            return backing.get(index).get();
        }

        @Override
        public int size() {
            return backing.size();
        }
    }
}
