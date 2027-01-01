package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.fixture.SensitiveValueMatcher;
import org.mockserver.llm.analysis.AgentRunVerdict.Problem;
import org.mockserver.llm.analysis.AgentRunVerdict.Problem.Kind;
import org.mockserver.llm.analysis.AgentRunVerdict.Result;
import org.mockserver.llm.analysis.AgentRunVerification.ExpectedTool;
import org.mockserver.llm.analysis.AgentRunVerification.Order;
import org.mockserver.llm.client.LlmClient;
import org.mockserver.llm.client.LlmClientRegistry;
import org.mockserver.llm.client.LlmProviderSniffer;
import org.mockserver.llm.client.LlmStreamUsageScanner;
import org.mockserver.llm.cost.LlmPricing;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.DeferredLogArgument;
import org.mockserver.matchers.HttpRequestMatcher;
import org.mockserver.matchers.MatcherBuilder;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.HttpResponseMatcher;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.matchers.MatchIndeterminacy;
import org.mockserver.matchers.MatchingTimeoutExecutor;
import org.mockserver.model.Body;
import org.mockserver.model.BodyWithContentType;
import org.mockserver.model.Completion;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.JsonBody;
import org.mockserver.model.LogEventRequestAndResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.RecordingHeaders;
import org.mockserver.model.RequestDefinition;
import org.mockserver.model.ResponseMatchingBody;
import org.mockserver.model.ToolUse;
import org.mockserver.model.Usage;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.time.EpochService;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblems;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static org.mockserver.model.HttpResponse.response;

/**
 * Checks one agent run against an {@link AgentRunVerification}: which tools it called, in what order and how often,
 * and what its model calls cost. Reads the matching entries of the event log by reference, decides on the raw
 * recorded values (so {@code redactSecretsInLog} never changes a verdict), then masks every value it reports.
 * <p>
 * The run's model calls are grouped into conversations (the main agent, each sub-agent, each side call): a call that
 * continues a conversation belongs to the recorded call whose history and answer it extends. The evidence is complete
 * only when every conversation's first call was recorded. A verdict is {@link Result#PASS} only when the recorded
 * evidence proves every check; when part of it is missing a check that needs it is {@link Result#INCONCLUSIVE},
 * unless what was seen already breaks an upper bound, which missing evidence can only make worse.
 * Called on the control plane only; nothing on the data plane refers to it.
 */
public class AgentRunVerifier {

    /** The most exchanges one run may have; a larger run is inconclusive. */
    public static final int MAX_EXCHANGES = 1_000;
    /** The most request and response body bytes one run may have; a larger run is inconclusive. */
    public static final long MAX_DECODED_BYTES = 64L * 1024 * 1024;
    public static final int MAX_PROBLEMS = 25;
    public static final int MAX_LISTED_CALLS = 50;
    /** The most tool calls one run's histories may hold; a run with more is inconclusive. */
    public static final int MAX_OBSERVED_CALLS = 10_000;
    /** The most arguments-matcher runs one check makes; beyond that the matchers are undecided. */
    public static final int MAX_ARGUMENT_MATCHES = 20_000;
    /** The most argument text those runs may read in all, since each run parses the arguments again. */
    public static final long MAX_MATCHED_ARGUMENT_CHARACTERS = 32L * 1024 * 1024;
    public static final int MAX_VALUE_CHARACTERS = 200;
    // SchemaProblems.shorten appends it to a cut value
    private static final String ELLIPSIS = "...";

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // the request-only entries HttpActionHandler writes for a response it streams when the reply is not logged
    private static final String STREAMED_LLM_MESSAGE_PREFIX = "returning streaming LLM response";
    private static final String STREAMED_SSE_MESSAGE_PREFIX = "returning SSE response";
    // endpoints of LLM APIs that generate nothing: token counts, model listings, moderation, files and batches
    private static final Pattern NON_GENERATING_PATH = Pattern.compile(
        "(?:/count_tokens|/input_tokens|:counttokens|/tokenize|/detokenize|/models(?:/[^/]*)?|/moderations|/files(?:/.*)?|/batches(?:/.*)?"
            + "|/api/(?:tags|pull|push|show|ps|version|create|copy|delete))/?$");
    private static final String READ_HINT = "Check the run's model calls are recorded whole: unset maxLoggedBodyBytes";
    private static final String FILTER_HINT = "Filter the run's model calls by path to leave out the embedding or rerank calls the price table does not hold";
    private static final String START_HINT = "Start each run from a fresh conversation with its own run value, and clear the log only when no run is in flight";
    private static final String AMBIGUOUS_HINT = "Give each conversation of a run its own opening message or tool-call ids, and clear the log only when no run is in flight";

    private final MockServerEventLog eventLog;
    private final Configuration configuration;
    private final MockServerLogger mockServerLogger;
    // a test lowers it rather than build 64 MB of bodies
    long maxDecodedBytes = MAX_DECODED_BYTES;
    int maxArgumentMatches = MAX_ARGUMENT_MATCHES;
    long maxMatchedArgumentCharacters = MAX_MATCHED_ARGUMENT_CHARACTERS;

    public AgentRunVerifier(MockServerEventLog eventLog, Configuration configuration, MockServerLogger mockServerLogger) {
        this.eventLog = Objects.requireNonNull(eventLog, "eventLog");
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.mockServerLogger = mockServerLogger != null ? mockServerLogger : new MockServerLogger(AgentRunVerifier.class);
    }

    /**
     * How long a check waits for a call of the run whose request is logged and whose reply is not yet: a stream's
     * reply is logged only once it ends, and a forwarded one just after its last chunk is written.
     */
    public static final long IN_FLIGHT_WAIT_MILLIS = 500;
    long inFlightWaitMillis = IN_FLIGHT_WAIT_MILLIS;

    /**
     * What the log lost since it was last cleared, as {@code /mockserver/verify} counts it.
     */
    static final class Loss {
        final long evicted;
        final long dropped;

        Loss(long evicted, long dropped) {
            this.evicted = evicted;
            this.dropped = dropped;
        }

        boolean any() {
            return evicted > 0 || dropped > 0;
        }
    }

    /**
     * Checks the run. Blocks until the log has been read, for at most {@code maxFutureTimeoutInMillis}; call it off the
     * event loop.
     */
    public AgentRunVerdict verify(AgentRunVerification verification) {
        return verify(verification, null);
    }

    /**
     * Checks as {@link #verify(AgentRunVerification)} does, and hands the evidence the verdict was decided on to
     * {@code inspection}, for the checks that report their own counts from it.
     */
    AgentRunVerdict verify(AgentRunVerification verification, Inspection inspection) {
        Objects.requireNonNull(verification, "verification");
        Snapshot snapshot = readSettled(verification.getRun(), verification.getPath());
        if (inspection != null && snapshot != null) {
            inspection.loss = snapshot.loss;
        }
        if (snapshot == null) {
            Evidence evidence = new Evidence(verification, new ArrayList<>(), new ArrayList<>());
            List<Problem> problems = new ArrayList<>();
            problems.add(new Problem(Kind.INCOMPLETE_EVIDENCE, null, null, null,
                "the event log could not be read within maxFutureTimeoutInMillis", "Check again when the server is less busy, or raise maxFutureTimeoutInMillis", null));
            return verdict(evidence, Result.INCONCLUSIVE, "inconclusive: the event log could not be read in time", problems, identityScrub());
        }
        return evaluateExchanges(verification, snapshot.exchanges, snapshot.loss, configuration.clusterVerifyFanIn(), inspection);
    }

    /**
     * The evidence a verdict was decided on: the selection's exchanges, its model calls with their prices, and the
     * count of each expected tool's matching calls.
     */
    static final class Inspection {
        Loss loss;
        List<Exchange> exchanges = new ArrayList<>();
        List<Exchange> priced = new ArrayList<>();
        List<Exchange> calls = new ArrayList<>();
        int[] toolCounts = new int[0];
        // the gaps every check shares: loss, fan-in and a call still in flight
        List<Gap> gaps = new ArrayList<>();
    }

    /**
     * The run's recorded request and response pairs, in log order, as recorded: <strong>not redacted</strong>, so a
     * caller must mask anything it shows.
     *
     * @param run  the run, or null for every request
     * @param path only requests whose path matches it as {@code /mockserver/retrieve} matches one, or null for every path
     */
    public List<LogEventRequestAndResponse> recordedExchanges(AgentRunSelector run, String path) {
        Snapshot snapshot = readRun(run, path);
        if (snapshot == null) {
            // an empty list would read as a run with no calls, and pass an "at most" check
            throw new EventLogUnreadableException();
        }
        List<LogEventRequestAndResponse> pairs = new ArrayList<>();
        for (Exchange exchange : snapshot.exchanges) {
            pairs.add(new LogEventRequestAndResponse().withHttpRequest(exchange.request).withHttpResponse(exchange.response));
        }
        return pairs;
    }

    /**
     * The event log could not be read within {@code maxFutureTimeoutInMillis}, so the run's exchanges are unknown.
     */
    public static final class EventLogUnreadableException extends IllegalStateException {
        public EventLogUnreadableException() {
            super("the event log could not be read within maxFutureTimeoutInMillis; check again when the server is less busy, or raise maxFutureTimeoutInMillis");
        }
    }

    private static final class Snapshot {
        final List<Exchange> exchanges;
        final Loss loss;

        Snapshot(List<Exchange> exchanges, Loss loss) {
            this.exchanges = exchanges;
            this.loss = loss;
        }
    }

    /**
     * The run's exchanges, re-read until no call that arrived lately is still without its reply, for at most
     * {@link #IN_FLIGHT_WAIT_MILLIS}. A call still without one afterwards is read as a call whose reply is unknown.
     */
    private Snapshot readSettled(AgentRunSelector run, String path) {
        Snapshot snapshot = readRun(run, path);
        // a call that arrived longer ago than a forward may wait for its upstream is not about to be answered
        Long socketTimeout = configuration.maxSocketTimeoutInMillis();
        long recentSince = EpochService.currentTimeMillis() - (socketTimeout != null ? socketTimeout : ConfigurationProperties.maxSocketTimeout());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(inFlightWaitMillis);
        long pause = 10;
        while (snapshot != null && awaitingReply(snapshot, recentSince)) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) {
                break;
            }
            try {
                pause(Math.min(remaining, pause));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            // each read scans the log on its consumer thread, so the reads are spaced out
            pause *= 2;
            snapshot = readRun(run, path);
        }
        return snapshot;
    }

    private static boolean awaitingReply(Snapshot snapshot, long recentSince) {
        for (Exchange exchange : snapshot.exchanges) {
            // only what may be a model call; one the reading does not recognise is still a gap, without the wait
            if (exchange.awaitingReply() && exchange.receivedAt >= recentSince && detect(exchange) != null) {
                return true;
            }
        }
        return false;
    }

    /** Waits between reads of the log while a call of the run is in flight. */
    protected void pause(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    private HttpRequestMatcher pathMatcher(String path) {
        return path == null ? null : new MatcherBuilder(configuration, mockServerLogger).transformsToMatcher(HttpRequest.request().withPath(path));
    }

    private Snapshot readRun(AgentRunSelector run, String path) {
        HttpRequestMatcher pathMatcher = pathMatcher(path);
        CompletableFuture<Snapshot> future = new CompletableFuture<>();
        eventLog.retrieveRequestResponseMessageLogEntriesWithLoss((entries, loss) -> {
            try {
                future.complete(new Snapshot(exchanges(entries, run, pathMatcher), new Loss(loss[0], loss[1])));
            } catch (RuntimeException e) {
                future.completeExceptionally(e);
            }
        });
        try {
            Long timeout = configuration.maxFutureTimeoutInMillis();
            return future.get(timeout != null ? timeout : ConfigurationProperties.maxFutureTimeout(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    // --- the run's exchanges ---

    static final class Exchange {
        HttpRequest request;
        HttpResponse response;
        // "llm" or "sse" when a mock streamed the reply and no reply entry carries it
        String streamedBy;
        Provider provider;
        // a generation call, not an embedding or rerank call that only costs
        boolean generates;
        int index;
        int number;
        String requestModel;
        ModelTurns turns;
        LlmResponseToolCalls.Result responseCalls;
        // the conversation: the recorded call this one extends, or null for the first call of a conversation
        Exchange parent;
        // nodes[k]: the node of its first k turns in the run's tree of turns
        TurnNode[] nodes;
        // the model turn its read response would add to the history; null when the response was not read
        String answerKey;
        // a request option billed above the price table's rates, or null
        String premiumOption;
        // a stream cut short, whose history a later call sent again: it answered nothing
        boolean retried;
        // recorded as a forward, and the host its entry says the forward was sent to (null when it says none)
        boolean forwarded;
        String forwardedTo;
        // what the cost check found it cost, once it has run
        Priced price;
        // logged on arrival, and when; and whether an entry that answers it (a reply, or none after a failed stream) is logged
        boolean received;
        long receivedAt;
        boolean replied;

        Exchange(HttpRequest request) {
            this.request = request;
        }

        boolean readable() {
            return turns != null && turns.unreadable == null;
        }

        // arrived, and nothing answering it is logged yet: it is still being answered, or was answered unrecorded
        boolean awaitingReply() {
            return received && !replied;
        }

        // certainly answered nothing the client could continue from
        boolean failed() {
            if (response == null) {
                return "llm".equals(streamedBy) && LlmResponseToolCalls.MOCKED_STREAMS_LOGGED;
            }
            Integer status = response.getStatusCode();
            return status != null && status >= 400;
        }

        int length() {
            return turns.turns.size();
        }

        // whether its answer can have reached the agent
        boolean answered() {
            return !failed() && !retried;
        }

        // a forwarded stream the client closed, or a mocked stream cut short for any reason (a reason is recorded only
        // for a cut; a forwarded stream marked truncated alone ended, and only its recording was cut)
        boolean cutShort() {
            return response != null && (response.containsHeader(RecordingHeaders.STREAM_CLOSED_BY_CLIENT)
                || response.containsHeader(RecordingHeaders.STREAM_INCOMPLETE_REASON));
        }

        boolean sameSystem(Exchange other) {
            return turns.system.equals(other.turns.system);
        }
    }

    private static List<Exchange> exchanges(List<LogEntry> entries, AgentRunSelector run, HttpRequestMatcher pathMatcher) {
        Map<Object, Exchange> byCorrelation = new LinkedHashMap<>();
        for (LogEntry entry : entries) {
            RequestDefinition definition = entry.getHttpRequest();
            if (!(definition instanceof HttpRequest) || entry.isDeleted()) {
                continue;
            }
            HttpRequest request = (HttpRequest) definition;
            if (run != null && !run.matches(request)) {
                continue;
            }
            if (pathMatcher != null && !entry.matches(pathMatcher)) {
                continue;
            }
            boolean arrival = entry.getType() == LogEntry.LogMessageType.RECEIVED_REQUEST;
            if (arrival && entry.getCorrelationId() == null) {
                // nothing could pair it with its reply
                continue;
            }
            Object key = entry.getCorrelationId() != null ? entry.getCorrelationId() : new Object();
            Exchange exchange = byCorrelation.computeIfAbsent(key, ignored -> new Exchange(request));
            if (arrival) {
                exchange.received = true;
                exchange.receivedAt = entry.getEpochTime();
                continue;
            }
            if (!exchange.replied) {
                // the request as the entry that answers it records it, after any filter or breakpoint changed it
                exchange.request = request;
                exchange.replied = true;
            }
            if (exchange.response == null && entry.getHttpResponse() != null) {
                exchange.response = entry.getHttpResponse();
            }
            if (entry.getType() == LogEntry.LogMessageType.FORWARDED_REQUEST) {
                exchange.forwarded = true;
                DeferredLogArgument forward = entry.forwardArgument();
                if (exchange.forwardedTo == null) {
                    // an entry without its curl argument names the target as the forwarded request does
                    exchange.forwardedTo = forward != null ? forward.forwardedToHost() : DeferredLogArgument.targetHost(request, null);
                }
            }
            String messageFormat = entry.getMessageFormat();
            if (messageFormat != null) {
                if (messageFormat.startsWith(STREAMED_LLM_MESSAGE_PREFIX)) {
                    exchange.streamedBy = "llm";
                } else if (messageFormat.startsWith(STREAMED_SSE_MESSAGE_PREFIX)) {
                    exchange.streamedBy = "sse";
                }
            }
        }
        return new ArrayList<>(byCorrelation.values());
    }

    // --- evaluation ---

    private static final class Evidence {
        final AgentRunVerification verification;
        final List<Exchange> exchanges;
        final List<Exchange> calls;
        final List<Exchange> costOnly = new ArrayList<>();
        List<ToolUse> observed = new ArrayList<>();
        BigDecimal costLowUsd;
        BigDecimal costHighUsd;
        boolean priced;
        int[] toolCounts = new int[0];

        Evidence(AgentRunVerification verification, List<Exchange> exchanges, List<Exchange> calls) {
            this.verification = verification;
            this.exchanges = exchanges;
            this.calls = calls;
        }
    }

    /**
     * What a gap in the evidence can hide from the tool checks: nothing, only tool calls (so a check that passes on
     * what was seen and needs no upper bound still passes), or anything.
     */
    enum ToolEffect {
        NONE, HIDES_CALLS, ALL,
        // the calls seen may include answers no client acted on, and calls may be missing: nothing is decided
        DOUBTS_CALLS
    }

    /**
     * A gap in the evidence, and which checks it leaves undecided.
     */
    static final class Gap {
        final String message;
        final String hint;
        final ToolEffect tools;
        final boolean cost;

        Gap(String message, String hint, ToolEffect tools, boolean cost) {
            this.message = message;
            this.hint = hint;
            this.tools = tools;
            this.cost = cost;
        }

        Problem problem(String location) {
            return new Problem(Kind.INCOMPLETE_EVIDENCE, location, null, null, message, hint, null);
        }
    }

    private static final class Outcome {
        Result result;
        final List<Problem> problems = new ArrayList<>();
        final List<String> headlines = new ArrayList<>();
        String passSummary;
    }

    AgentRunVerdict evaluate(AgentRunVerification verification, List<LogEntry> entries, Loss loss, boolean fanIn) {
        return evaluateExchanges(verification, exchanges(entries, verification.getRun(), pathMatcher(verification.getPath())), loss, fanIn, null);
    }

    private AgentRunVerdict evaluateExchanges(AgentRunVerification verification, List<Exchange> exchanges, Loss loss, boolean fanIn, Inspection inspection) {
        UnaryOperator<String> scrub = scrubber(exchanges);
        List<Gap> gaps = new ArrayList<>();
        if (loss.any()) {
            gaps.add(lossGap(loss));
        }
        if (fanIn) {
            gaps.add(new Gap("cluster fan-in is on, and this check reads only this node's log",
                "Send all of the run's requests to one node, or check each node and combine the results", ToolEffect.ALL, true));
        }
        if (inspection != null) {
            inspection.exchanges = exchanges;
            inspection.gaps = new ArrayList<>(gaps);
        }
        if (exchanges.isEmpty()) {
            return runNotFound(new Evidence(verification, exchanges, new ArrayList<>()), "no requests were recorded for the run",
                verification.getRun() != null
                    ? "Check the agent sends " + verification.getRun() + " with this value on every model call, and that the log was not cleared before the check"
                    : "Check the agent's model calls reach MockServer, and that the log was not cleared before the check",
                gaps, scrub);
        }
        if (exchanges.size() > MAX_EXCHANGES) {
            return tooLarge(new Evidence(verification, exchanges, new ArrayList<>()),
                exchanges.size() + " requests were recorded for the run, more than the " + MAX_EXCHANGES + " one check reads", scrub);
        }
        Evidence evidence = classify(exchanges, verification);
        List<Exchange> calls = evidence.calls;
        Gap awaiting = awaitingGap(calls, evidence.costOnly);
        if (awaiting != null) {
            gaps.add(awaiting);
            if (inspection != null) {
                inspection.gaps.add(awaiting);
            }
        }
        if (inspection != null) {
            inspection.calls = calls;
            inspection.priced = new ArrayList<>(calls);
            inspection.priced.addAll(evidence.costOnly);
        }
        if (calls.isEmpty()) {
            return runNotFound(evidence, exchanges.size() + " " + plural(exchanges.size(), "request was", "requests were") + " recorded for the run, but none is a model call",
                "Name the provider, or the path the model calls are sent to", gaps, scrub);
        }
        long bodyBytes = 0;
        List<Exchange> read = new ArrayList<>(calls);
        read.addAll(evidence.costOnly);
        for (Exchange call : read) {
            bodyBytes += length(call.request.getBodyAsRawBytes()) + (call.response != null ? length(call.response.getBodyAsRawBytes()) : 0);
        }
        if (bodyBytes > maxDecodedBytes) {
            return tooLarge(evidence, "the run's model calls hold " + bodyBytes + " bytes of bodies, more than the " + maxDecodedBytes + " one check reads", scrub);
        }
        for (Exchange call : evidence.costOnly) {
            readCall(call);
        }
        for (Exchange call : calls) {
            readCall(call);
            if (call.readable()) {
                int inHistory = 0;
                for (ModelTurns.Turn turn : call.turns.turns) {
                    inHistory += turn.calls.size();
                }
                if (inHistory > MAX_OBSERVED_CALLS) {
                    return tooLarge(evidence, "a model call's history holds " + inHistory + " tool calls, more than the " + MAX_OBSERVED_CALLS + " one check reads", scrub);
                }
            }
        }
        gaps.addAll(conversations(evidence));

        List<Outcome> outcomes = new ArrayList<>();
        if (verification.hasAnyToolCheck()) {
            outcomes.add(toolOutcome(evidence, gaps, scrub));
            if (inspection != null) {
                inspection.toolCounts = evidence.toolCounts;
            }
        }
        Outcome cost = costOutcome(evidence, gaps, scrub);
        if (verification.getMaxCostUsd() != null) {
            outcomes.add(cost);
        }
        return combine(evidence, outcomes, scrub);
    }

    private static Gap lossGap(Loss loss) {
        List<String> parts = new ArrayList<>();
        if (loss.evicted > 0) {
            parts.add("evicted " + loss.evicted + " " + plural(loss.evicted, "entry", "entries"));
        }
        if (loss.dropped > 0) {
            parts.add("dropped " + loss.dropped + " " + plural(loss.dropped, "event", "events") + " before recording them");
        }
        return new Gap("the event log is not a complete record: it " + String.join(" and ", parts) + " since it was last cleared",
            "Raise maxLogEntries or maxEventLogSizeInBytes, or lower the log level; clear the log only when no run is in flight", ToolEffect.HIDES_CALLS, true);
    }

    /**
     * Sorts the run's requests: generation calls are model calls; embedding and rerank calls only cost; token counts,
     * model listings and other endpoints that generate nothing are left out.
     */
    // a model call of the run whose request is logged and whose reply is not: it may hold any tool call and cost
    private static Gap awaitingGap(List<Exchange> calls, List<Exchange> costOnly) {
        List<String> numbers = new ArrayList<>();
        int awaiting = 0;
        for (Exchange call : calls) {
            if (call.awaitingReply()) {
                awaiting++;
                numbers.add(String.valueOf(call.number));
            }
        }
        for (Exchange call : costOnly) {
            if (call.awaitingReply()) {
                awaiting++;
            }
        }
        if (awaiting == 0) {
            return null;
        }
        String which = numbers.isEmpty() ? "a call of the run" : "model call " + String.join(", ", numbers.subList(0, Math.min(numbers.size(), 5)));
        return new Gap(which + " had no reply in the log when the check read it: it was still being answered, or was answered without a recorded reply",
            "Check the run once the agent has read every reply to its end", ToolEffect.HIDES_CALLS, true);
    }

    private static Evidence classify(List<Exchange> exchanges, AgentRunVerification verification) {
        List<Exchange> calls = new ArrayList<>();
        Evidence evidence = new Evidence(verification, exchanges, calls);
        Provider firstDetected = null;
        List<Exchange> kept = new ArrayList<>();
        List<Provider> detected = new ArrayList<>();
        for (Exchange exchange : exchanges) {
            Provider provider = detect(exchange);
            String method = exchange.request.getMethod() != null ? exchange.request.getMethod().getValue() : null;
            String path = exchange.request.getPath() != null ? exchange.request.getPath().getValue() : null;
            Provider named = verification.getProvider() != null ? verification.getProvider() : provider;
            if (method != null && !"POST".equalsIgnoreCase(method)) {
                // a listing, or a poll of a background response that its creating call already accounts for
                continue;
            }
            Optional<LlmProviderSniffer.Operation> operation = LlmProviderSniffer.accountableOperation(named, method, path);
            if (operation.isPresent()) {
                exchange.generates = operation.get().isCompletion();
            } else {
                String lowerPath = path == null ? "" : path.toLowerCase(Locale.ROOT).replaceFirst("\\?.*$", "");
                boolean nonGenerating = NON_GENERATING_PATH.matcher(lowerPath).find();
                // a gateway path of its own: a call whose body a provider's reader recognises, or any call on the path asked for
                if (nonGenerating || (provider == null && verification.getPath() == null)) {
                    continue;
                }
                exchange.generates = true;
            }
            if (firstDetected == null && provider != null) {
                firstDetected = provider;
            }
            kept.add(exchange);
            detected.add(provider);
        }
        for (int i = 0; i < kept.size(); i++) {
            Exchange exchange = kept.get(i);
            Provider provider = verification.getProvider();
            if (provider == null) {
                provider = detected.get(i) != null ? detected.get(i) : firstDetected;
            }
            exchange.provider = provider;
            if (exchange.generates) {
                exchange.index = calls.size();
                exchange.number = calls.size() + 1;
                calls.add(exchange);
            } else {
                evidence.costOnly.add(exchange);
            }
        }
        return evidence;
    }

    private static Provider detect(Exchange exchange) {
        try {
            return LlmProviderSniffer.detectForAnalysis(exchange.request, exchange.response).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void readCall(Exchange call) {
        call.responseCalls = call.provider != null
            ? LlmResponseToolCalls.read(call.provider, call.response, call.streamedBy)
            : LlmResponseToolCalls.Result.not(LlmResponseToolCalls.Status.UNREADABLE, "its provider could not be detected");
        JsonNode requestJson;
        try {
            String body = call.request.getBodyAsString();
            requestJson = body != null && !body.isEmpty() ? OBJECT_MAPPER.readTree(body) : null;
        } catch (Exception e) {
            requestJson = null;
        }
        if (requestJson != null && requestJson.path("model").isTextual() && !requestJson.path("model").asText().isEmpty()) {
            call.requestModel = requestJson.path("model").asText();
        }
        if (requestJson != null) {
            // Anthropic bills fast mode and US-only inference above its list prices
            JsonNode speed = requestJson.path("speed");
            JsonNode geography = requestJson.path("inference_geo");
            if (!speed.isMissingNode() && !speed.isNull() && !"standard".equals(speed.asText())) {
                call.premiumOption = "speed " + speed.asText();
            } else if (!geography.isMissingNode() && !geography.isNull() && !"global".equals(geography.asText())) {
                call.premiumOption = "inference_geo " + geography.asText();
            }
        }
        if (call.request.containsHeader(MockServerEventLog.TRUNCATED_BODY_HEADER)) {
            call.turns = ModelTurns.unreadable("its body was cut to maxLoggedBodyBytes when it was logged");
        } else if (!AgentRunVerification.isChatProvider(call.provider)) {
            call.turns = ModelTurns.unreadable(call.provider == null ? "its provider could not be detected" : call.provider + " has no chat API to read");
        } else {
            call.turns = ModelTurns.request(call.provider, requestJson);
        }
    }

    // --- conversations ---

    /**
     * The run's histories as a tree of turns: calls whose first k turns are the same share the node at depth k, so
     * each turn is compared once, however many calls repeat it.
     */
    private static final class TurnNode {
        private String onlyKey;
        private TurnNode onlyChild;
        private Map<String, TurnNode> children;
        // the calls whose whole history ends at this node, and those whose history holds a model turn after it,
        // oldest first; null until one is added, as most nodes have neither
        private List<Exchange> answered;
        private List<Exchange> continuedBy;

        List<Exchange> answered() {
            return answered != null ? answered : Collections.emptyList();
        }

        List<Exchange> continuedBy() {
            return continuedBy != null ? continuedBy : Collections.emptyList();
        }

        void answeredBy(Exchange call) {
            answered = answered != null ? answered : new ArrayList<>(1);
            answered.add(call);
        }

        void continuedBy(Exchange call) {
            continuedBy = continuedBy != null ? continuedBy : new ArrayList<>(1);
            continuedBy.add(call);
        }

        TurnNode child(String key) {
            if (onlyChild == null) {
                onlyKey = key;
                onlyChild = new TurnNode();
                return onlyChild;
            }
            if (onlyKey.equals(key)) {
                return onlyChild;
            }
            if (children == null) {
                children = new HashMap<>();
            }
            return children.computeIfAbsent(key, ignored -> new TurnNode());
        }
    }

    private static final class ObservedTurn {
        final double time;
        final int order;
        final List<ToolUse> calls;

        ObservedTurn(double time, int order, List<ToolUse> calls) {
            this.time = time;
            this.order = order;
            this.calls = calls;
        }
    }

    /**
     * Groups the model calls into conversations, finds the tool calls the run made, in the order the model asked for
     * them, and returns the gaps in that evidence.
     */
    private static List<Gap> conversations(Evidence evidence) {
        List<Exchange> calls = evidence.calls;
        Map<String, Gap> gaps = new LinkedHashMap<>();
        TurnNode root = new TurnNode();
        Map<String, Exchange> byResponseId = new HashMap<>();
        for (Exchange call : calls) {
            if (!call.readable()) {
                continue;
            }
            List<ModelTurns.Turn> turns = call.turns.turns;
            call.nodes = new TurnNode[turns.size() + 1];
            call.nodes[0] = root;
            for (int k = 0; k < turns.size(); k++) {
                call.nodes[k + 1] = call.nodes[k].child(turns.get(k).key);
                if (turns.get(k).model) {
                    call.nodes[k].continuedBy(call);
                }
            }
            if (call.responseCalls.isRead()) {
                call.answerKey = ModelTurns.modelKey(call.responseCalls.getCalls());
            }
        }
        List<ObservedTurn> observed = new ArrayList<>();
        Set<TurnNode> counted = new HashSet<>();
        int unrecorded = 0;
        int order = 0;
        boolean anyUnreadable = false;
        for (Exchange call : calls) {
            int number = call.number;
            if (!call.readable()) {
                anyUnreadable = true;
                gaps.putIfAbsent("unreadable", new Gap("model call " + number + "'s request could not be read (" + call.turns.unreadable
                    + "), so the calls it led to, and whether earlier calls of its conversation are missing, are not known", READ_HINT, ToolEffect.HIDES_CALLS, true));
                continue;
            }
            ModelTurns turns = call.turns;
            if (turns.unknownShape != null) {
                gaps.putIfAbsent("shape", new Gap("model call " + number + "'s history holds " + turns.unknownShape + ", which this check does not read",
                    "Check MockServer reads every tool-call shape the agent's provider uses", ToolEffect.ALL, false));
            }
            // find the call this one extends
            if (turns.previousResponseId != null || turns.conversationId != null) {
                call.parent = storedParent(call, calls, byResponseId);
                if (call.parent == null) {
                    gaps.putIfAbsent("start" + number, new Gap("model call " + number + " continues a conversation the provider stores ("
                        + (turns.previousResponseId != null ? "previous_response_id" : "conversation") + "), and the call that started it was not recorded, so earlier calls may be missing",
                        START_HINT, ToolEffect.ALL, true));
                }
            } else if (turns.continues()) {
                call.parent = prefixParent(call);
                if (call.parent == null) {
                    gaps.putIfAbsent("start" + number, new Gap("model call " + number + " continues a conversation whose first call was not recorded"
                        + (anyUnreadable ? " or could not be read" : "") + ", so calls before it may be missing; tool calls already in its history are not counted",
                        START_HINT, ToolEffect.ALL, true));
                } else if (answeredAlike(call) > 1) {
                    gaps.putIfAbsent("ambiguous", new Gap("model call " + number + " continues a history that more than one recorded call answered, "
                        + "so which conversation it belongs to, and whether that conversation's earlier calls are missing, is not known", AMBIGUOUS_HINT, ToolEffect.DOUBTS_CALLS, true));
                }
            }
            for (Exchange earlier : call.nodes[call.length()].answered()) {
                if (earlier.parent == call.parent && earlier.cutShort()) {
                    earlier.retried = true;
                }
            }
            if (call.parent != null) {
                Exchange sibling = answeredSibling(call);
                if (sibling != null) {
                    gaps.putIfAbsent("ambiguous", new Gap("model call " + number + " repeats the history of model call " + sibling.number
                        + ", which was answered, so it is a retry of an answer the agent may not have acted on, or another conversation whose earlier calls may be missing",
                        AMBIGUOUS_HINT, ToolEffect.DOUBTS_CALLS, true));
                }
            }
            // the model turns its history holds that no recorded call answered
            if (call.parent != null && call.parent.readable() && turns.previousResponseId == null && turns.conversationId == null) {
                for (int k = call.parent.length() + 1; k < call.length(); k++) {
                    ModelTurns.Turn turn = turns.turns.get(k);
                    if (turn.model && counted.add(call.nodes[k + 1])) {
                        unrecorded++;
                        observed.add(new ObservedTurn(call.index - 0.5, order++, turn.calls));
                    }
                }
            }
            call.nodes[call.length()].answeredBy(call);
            if (call.responseCalls.responseId != null) {
                byResponseId.put(call.responseCalls.responseId, call);
            }
        }
        // the calls each recorded model call asked for: from its response, or from a later history that holds its answer
        for (Exchange call : calls) {
            if (!call.readable()) {
                continue;
            }
            LlmResponseToolCalls.Result response = call.responseCalls;
            List<ToolUse> answer = null;
            if (response.isRead()) {
                answer = response.getCalls();
            } else if (!call.answered()) {
                // a mocked stream that failed before its first byte sent nothing, and a closed stream was sent again
                answer = Collections.emptyList();
            } else {
                ModelTurns.Turn revealed = revealedAnswer(call);
                if (revealed != null) {
                    answer = revealed.calls;
                } else if (response.unknownShape != null) {
                    gaps.putIfAbsent("shape", new Gap("model call " + call.number + "'s response holds " + response.unknownShape + ", which this check does not read",
                        "Check MockServer reads every tool-call shape the agent's provider uses", ToolEffect.ALL, false));
                } else {
                    String streamHint = "llm".equals(call.streamedBy) && !LlmResponseToolCalls.MOCKED_STREAMS_LOGGED
                        ? "End the run with a model call the mock answers without streaming, or check only what the run's requests show (IN_ORDER or ANY_ORDER with no maxCalls)"
                        : READ_HINT + ", and serve or forward them without streaming";
                    gaps.putIfAbsent("answer", new Gap("the tool calls in model call " + call.number + "'s response could not be read: " + response.getReason(),
                        streamHint, ToolEffect.HIDES_CALLS, false));
                }
            }
            // each recorded call's answer counts, even when another call gave the same answer to the same history
            if (answer != null) {
                observed.add(new ObservedTurn(call.index, order++, answer));
            }
        }
        if (unrecorded > 0) {
            gaps.putIfAbsent("unrecorded", new Gap(unrecorded + " model " + plural(unrecorded, "answer is", "answers are") + " in the run's histories, but the "
                + plural(unrecorded, "call that made it was", "calls that made them were") + " not recorded",
                "Send every model call of the run through MockServer with the run value", ToolEffect.HIDES_CALLS, true));
        }
        observed.sort(Comparator.<ObservedTurn>comparingDouble(turn -> turn.time).thenComparingInt(turn -> turn.order));
        List<ToolUse> toolCalls = new ArrayList<>();
        for (ObservedTurn turn : observed) {
            toolCalls.addAll(turn.calls);
        }
        evidence.observed = toolCalls;
        return new ArrayList<>(gaps.values());
    }

    /**
     * The recorded call whose history and answer this one extends: the deepest, and of equals the latest with the same
     * system prompt, else the latest (a retry). A call that failed answered nothing to extend.
     */
    private static Exchange prefixParent(Exchange call) {
        List<ModelTurns.Turn> turns = call.turns.turns;
        for (int k = turns.size() - 1; k >= 0; k--) {
            if (!turns.get(k).model) {
                continue;
            }
            List<Exchange> candidates = call.nodes[k].answered();
            Exchange latest = null;
            for (int c = candidates.size() - 1; c >= 0; c--) {
                Exchange candidate = candidates.get(c);
                if (candidate.answered() && answers(candidate, turns.get(k).key)) {
                    if (candidate.sameSystem(call)) {
                        return candidate;
                    }
                    if (latest == null) {
                        latest = candidate;
                    }
                }
            }
            if (latest != null) {
                return latest;
            }
        }
        return null;
    }

    private static boolean answers(Exchange candidate, String modelTurnKey) {
        return candidate.answerKey == null || candidate.answerKey.equals(modelTurnKey);
    }

    // how many recorded calls could be the parent this call was given: one when only one has its system prompt
    private static int answeredAlike(Exchange call) {
        int k = call.parent.length();
        int alike = 0;
        int sameSystem = 0;
        for (Exchange candidate : call.nodes[k].answered()) {
            if (candidate.answered() && answers(candidate, call.turns.turns.get(k).key)) {
                alike++;
                if (candidate.sameSystem(call)) {
                    sameSystem++;
                }
            }
        }
        return sameSystem == 1 ? 1 : alike;
    }

    // an earlier call with the same parent and the same whole history whose answer can have reached the agent
    private static Exchange answeredSibling(Exchange call) {
        for (Exchange earlier : call.nodes[call.length()].answered()) {
            if (earlier.parent == call.parent && earlier.answered()) {
                return earlier;
            }
        }
        return null;
    }

    private static Exchange storedParent(Exchange call, List<Exchange> calls, Map<String, Exchange> byResponseId) {
        if (call.turns.previousResponseId != null) {
            return byResponseId.get(call.turns.previousResponseId);
        }
        for (int i = call.index - 1; i >= 0; i--) {
            Exchange earlier = calls.get(i);
            if (earlier.readable() && call.turns.conversationId.equals(earlier.turns.conversationId)) {
                return earlier;
            }
        }
        return null;
    }

    /**
     * The answer to a call whose response was not read, from the first later history that holds it. That history may
     * hold another answer to the same history instead, but then the tool checks are already inconclusive: an
     * answered twin, or a parent that is not unique.
     */
    private static ModelTurns.Turn revealedAnswer(Exchange call) {
        int length = call.length();
        for (Exchange later : call.nodes[length].continuedBy()) {
            if (later.index > call.index) {
                return later.turns.turns.get(length);
            }
        }
        return null;
    }

    // --- tool checks ---

    private Outcome toolOutcome(Evidence evidence, List<Gap> allGaps, UnaryOperator<String> scrub) {
        AgentRunVerification verification = evidence.verification;
        List<Gap> gaps = new ArrayList<>();
        for (Gap gap : allGaps) {
            if (gap.tools != ToolEffect.NONE) {
                gaps.add(gap);
            }
        }
        ToolMatcher matcher = new ToolMatcher(verification.getExpectedTools(), evidence.observed, scrub);
        List<Finding> findings = new ArrayList<>();
        if (verification.hasToolCheck()) {
            if (verification.getOrder() == Order.STRICT) {
                strict(matcher, findings);
            } else {
                if (verification.getOrder() == Order.IN_ORDER) {
                    inOrder(matcher, findings);
                }
                counts(matcher, verification.getOrder(), findings);
            }
        }
        evidence.toolCounts = new int[matcher.tools.size()];
        for (int t = 0; t < matcher.tools.size() && !matcher.undecided; t++) {
            evidence.toolCounts[t] = matcher.count(t);
        }
        Integer maxToolCalls = verification.getMaxToolCalls();
        int callCount = evidence.observed.size();
        if (maxToolCalls != null && callCount > maxToolCalls) {
            findings.add(new Finding(new Problem(Kind.TOO_MANY_CALLS, "$.maxToolCalls", "at most " + maxToolCalls, String.valueOf(callCount),
                "the run made " + callCount + " tool " + plural(callCount, "call", "calls"),
                "Look for repeated tool calls with explainAgentRun", null),
                callCount + " tool calls exceed the limit of " + maxToolCalls, true));
        }
        if (matcher.undecided) {
            gaps.add(new Gap(matcher.stopped
                ? "the check stopped matching arguments after " + (matcher.runs - 1) + " matcher runs, the most one check makes"
                : "an arguments matcher could not decide within regexMatchingTimeoutMillis",
                matcher.stopped
                    ? "List fewer tools with arguments, or check the run's calls in smaller runs"
                    : "Simplify the arguments regex or JSON path, or raise regexMatchingTimeoutMillis", ToolEffect.ALL, false));
        }

        Outcome outcome = new Outcome();
        boolean doubted = gaps.stream().anyMatch(gap -> gap.tools == ToolEffect.DOUBTS_CALLS);
        boolean definiteFailure = !doubted && findings.stream().anyMatch(finding -> finding.definite);
        boolean anyGapAlways = doubted || gaps.stream().anyMatch(gap -> gap.tools == ToolEffect.ALL);
        boolean anyGap = !gaps.isEmpty();
        if (definiteFailure) {
            outcome.result = Result.FAIL;
        } else if (anyGapAlways || (anyGap && (!findings.isEmpty() || verification.toolChecksNeedAnUpperBound()))) {
            outcome.result = Result.INCONCLUSIVE;
        } else if (!findings.isEmpty()) {
            outcome.result = Result.FAIL;
        } else {
            outcome.result = Result.PASS;
        }
        // a definite failure first, so the summary names what certainly went wrong; when inconclusive, why first
        findings.sort((one, other) -> Boolean.compare(other.definite, one.definite));
        if (outcome.result == Result.INCONCLUSIVE) {
            for (Gap gap : gaps) {
                outcome.problems.add(scrubbed(gap.problem("$.run"), scrub));
                outcome.headlines.add("inconclusive: " + gap.message);
            }
        }
        for (Finding finding : findings) {
            outcome.problems.add(finding.problem);
            outcome.headlines.add(finding.headline);
        }
        outcome.passSummary = toolPassSummary(verification, callCount);
        return outcome;
    }

    private static String toolPassSummary(AgentRunVerification verification, int callCount) {
        List<String> parts = new ArrayList<>();
        String calls = callCount + " tool " + plural(callCount, "call", "calls");
        if (verification.hasToolCheck()) {
            switch (verification.getOrder()) {
                case STRICT:
                    parts.add(calls + ", exactly as expected");
                    break;
                case IN_ORDER:
                    parts.add(calls + " in the expected order");
                    break;
                default:
                    parts.add(calls + " with the expected counts");
                    break;
            }
        }
        if (verification.getMaxToolCalls() != null) {
            parts.add(verification.hasToolCheck() ? "at most " + verification.getMaxToolCalls() + " allowed" : calls + " of at most " + verification.getMaxToolCalls());
        }
        return String.join(", ", parts);
    }

    private static final class Finding {
        final Problem problem;
        final String headline;
        // what was seen already breaks an upper bound, which missing evidence cannot undo
        final boolean definite;

        Finding(Problem problem, String headline, boolean definite) {
            this.problem = problem;
            this.headline = headline;
            this.definite = definite;
        }
    }

    private static BodyWithContentType<?> responseBody(Body<?> argumentsBody) {
        // a JSON matcher is already a response body; the others need wrapping to match one
        return argumentsBody instanceof BodyWithContentType ? (BodyWithContentType<?>) argumentsBody : new ResponseMatchingBody(argumentsBody);
    }

    /**
     * Matches the expected tools against the observed calls: names first, then arguments, each pair at most once.
     */
    private final class ToolMatcher {
        final List<ExpectedTool> tools;
        final List<ToolUse> calls;
        final UnaryOperator<String> scrub;
        final HttpResponseMatcher[] argumentMatchers;
        final HttpResponse[] argumentBodies;
        // per tool with an arguments matcher, per call: 0 not yet matched, 1 matches, 2 does not
        final byte[][] matched;
        // once a matcher is undecided the check is inconclusive, so no further matcher is run
        boolean undecided;
        boolean stopped;
        int runs;
        long matchedCharacters;
        // the tools IN_ORDER already reported as missing, so the count check does not report them again
        boolean[] reportedByOrder;

        ToolMatcher(List<ExpectedTool> tools, List<ToolUse> calls, UnaryOperator<String> scrub) {
            this.tools = tools != null ? tools : new ArrayList<>();
            this.calls = calls;
            this.scrub = scrub;
            this.argumentMatchers = new HttpResponseMatcher[this.tools.size()];
            this.argumentBodies = new HttpResponse[calls.size()];
            this.matched = new byte[this.tools.size()][];
            for (int t = 0; t < this.tools.size(); t++) {
                if (this.tools.get(t).getArgumentsBody() != null) {
                    argumentMatchers[t] = new HttpResponseMatcher(configuration, mockServerLogger, response().withBody(responseBody(this.tools.get(t).getArgumentsBody())));
                }
            }
        }

        boolean sameName(int tool, int call) {
            return tools.get(tool).getName().equals(calls.get(call).getName());
        }

        boolean matches(int tool, int call) {
            if (!sameName(tool, call)) {
                return false;
            }
            Pattern pattern = tools.get(tool).getArgumentsPattern();
            if (argumentMatchers[tool] == null && pattern == null) {
                return true;
            }
            if (matched[tool] == null) {
                matched[tool] = new byte[calls.size()];
            }
            if (matched[tool][call] != 0) {
                return matched[tool][call] == 1;
            }
            if (undecided) {
                return false;
            }
            String text = calls.get(call).getArguments();
            matchedCharacters += text == null ? 0 : text.length();
            if (++runs > maxArgumentMatches || matchedCharacters > maxMatchedArgumentCharacters) {
                undecided = true;
                stopped = true;
                return false;
            }
            long mark = MatchIndeterminacy.mark();
            boolean matches;
            if (pattern != null) {
                // an older check's regex, found anywhere in the argument text; null when it timed out
                Boolean found = text == null ? Boolean.FALSE : MatchingTimeoutExecutor.applyRegexWithTimeout(MatchingTimeoutExecutor.regexMatchingTimeoutMillis(configuration),
                    "agent run tool arguments", pattern, text, input -> pattern.matcher(input).find(), null);
                undecided |= found == null;
                matches = Boolean.TRUE.equals(found);
            } else {
                matches = argumentMatchers[tool].matches(null, arguments(call));
            }
            if (MatchIndeterminacy.since(mark)) {
                undecided = true;
            }
            matched[tool][call] = (byte) (matches ? 1 : 2);
            return matches;
        }

        int first(int tool, int from) {
            for (int call = from; call < calls.size(); call++) {
                if (matches(tool, call)) {
                    return call;
                }
            }
            return -1;
        }

        int firstByName(int tool, int from) {
            for (int call = from; call < calls.size(); call++) {
                if (sameName(tool, call)) {
                    return call;
                }
            }
            return -1;
        }

        int count(int tool) {
            int count = 0;
            for (int call = 0; call < calls.size(); call++) {
                if (matches(tool, call)) {
                    count++;
                }
            }
            return count;
        }

        private HttpResponse arguments(int call) {
            if (argumentBodies[call] == null) {
                String arguments = calls.get(call).getArguments();
                argumentBodies[call] = response().withBody(JsonBody.json(arguments == null || arguments.isEmpty() ? "{}" : arguments));
            }
            return argumentBodies[call];
        }

        /**
         * Why a call's arguments failed the tool's JSON Schema, masked; empty for other matchers.
         */
        List<SchemaProblem> schemaProblems(int tool, int call) {
            if (argumentMatchers[tool] == null) {
                return null;
            }
            MatchDifference context = new MatchDifference(true, null).suppressMatchResultLogging();
            argumentMatchers[tool].matches(context, arguments(call));
            List<SchemaProblem> problems = new ArrayList<>();
            for (SchemaProblem problem : context.getSchemaProblems(MatchDifference.Field.BODY)) {
                problems.add(problem.toBuilder()
                    .location(scrub.apply(problem.getLocation()))
                    .pointer(scrub.apply(problem.getPointer()))
                    .expected(scrub.apply(problem.getExpected()))
                    .found(scrub.apply(problem.getFound()))
                    .message(Objects.requireNonNullElse(scrub.apply(problem.getMessage()), ""))
                    .hint(scrub.apply(problem.getHint()))
                    .build());
            }
            return problems;
        }

        String name(int tool) {
            return scrub.apply(tools.get(tool).getName());
        }

        String callName(int call) {
            return scrub.apply(calls.get(call).getName());
        }

        String expectedArguments(int tool) {
            JsonNode arguments = tools.get(tool).getArguments();
            return arguments == null ? null : scrub.apply(arguments.toString());
        }

        String foundArguments(int call) {
            return scrub.apply(calls.get(call).getArguments());
        }
    }

    private static void strict(ToolMatcher matcher, List<Finding> findings) {
        int expected = matcher.tools.size();
        int observed = matcher.calls.size();
        for (int i = 0; i < Math.max(expected, observed); i++) {
            int number = i + 1;
            if (i < expected && i < observed) {
                if (!matcher.sameName(i, i)) {
                    String message = "call " + number + " is " + matcher.callName(i) + ", not " + matcher.name(i);
                    findings.add(new Finding(new Problem(Kind.UNEXPECTED_CALL, "$.expectedTools[" + i + "]", matcher.name(i),
                        matcher.callName(i) + " at call " + number, message,
                        "Fix the agent's calls, or use IN_ORDER if other calls are allowed", null), message, false));
                } else if (!matcher.matches(i, i)) {
                    String message = "call " + number + " to " + matcher.name(i) + " has other arguments";
                    findings.add(new Finding(new Problem(Kind.ARGUMENTS_MISMATCH, "$.expectedTools[" + i + "].arguments", matcher.expectedArguments(i),
                        matcher.foundArguments(i), message, "Compare the arguments the agent sent with the expected arguments",
                        matcher.schemaProblems(i, i)), message, false));
                }
            } else if (i < expected) {
                String message = matcher.name(i) + " was not called as call " + number;
                findings.add(new Finding(new Problem(Kind.MISSING_CALL, "$.expectedTools[" + i + "]", matcher.name(i) + " as call " + number,
                    observed + " tool " + plural(observed, "call", "calls"), message,
                    "Check the agent calls " + matcher.name(i) + ", and that every one of its model calls carries the run value", null), message, false));
            } else {
                String message = expected == 0
                    ? matcher.callName(i) + " was called, but the run should make no tool calls"
                    : "call " + number + " to " + matcher.callName(i) + " is not in the expected list";
                findings.add(new Finding(new Problem(Kind.UNEXPECTED_CALL, "$.expectedTools", expected + " tool " + plural(expected, "call", "calls"),
                    matcher.callName(i) + " at call " + number, message,
                    "Fix the agent's calls, or use IN_ORDER if other calls are allowed", null), message, true));
            }
        }
    }

    private static void inOrder(ToolMatcher matcher, List<Finding> findings) {
        int position = 0;
        int previousTool = -1;
        int previousCall = -1;
        boolean[] reported = new boolean[matcher.tools.size()];
        boolean[] used = new boolean[matcher.calls.size()];
        for (int t = 0; t < matcher.tools.size(); t++) {
            if (matcher.tools.get(t).getMinCalls() < 1) {
                continue;
            }
            int call = matcher.first(t, position);
            if (call >= 0) {
                position = call + 1;
                previousTool = t;
                previousCall = call;
                used[call] = true;
                continue;
            }
            reported[t] = true;
            String name = matcher.name(t);
            int earlier = -1;
            int matching = 0;
            for (int c = 0; c < position; c++) {
                if (matcher.matches(t, c)) {
                    matching++;
                    if (earlier < 0 && !used[c]) {
                        earlier = c;
                    }
                }
            }
            if (earlier >= 0 && previousTool >= 0) {
                String previous = matcher.name(previousTool);
                findings.add(new Finding(new Problem(Kind.WRONG_ORDER, "$.expectedTools[" + t + "]", name + " after " + previous,
                    name + " at call " + (earlier + 1) + ", " + previous + " at call " + (previousCall + 1),
                    "no call to " + name + " follows " + previous,
                    "Fix the agent's order, or use ANY_ORDER if order does not matter", null),
                    name + " was called before " + previous, false));
            } else if (matching > 0) {
                // every matching call is already taken by an earlier entry of the list
                int listed = 0;
                for (int other = 0; other <= t; other++) {
                    if (matcher.tools.get(other).getMinCalls() >= 1 && matcher.tools.get(other).getName().equals(matcher.tools.get(t).getName())) {
                        listed++;
                    }
                }
                String message = name + " is listed " + listed + " times but was called " + matching + " " + plural(matching, "time", "times");
                findings.add(new Finding(new Problem(Kind.TOO_FEW_CALLS, "$.expectedTools[" + t + "]", listed + " calls to " + name, String.valueOf(matching),
                    message, "Check the agent calls " + name + " once for each entry of expectedTools", null), message, false));
            } else {
                findings.add(missingOrMismatched(matcher, t, position));
            }
        }
        matcher.reportedByOrder = reported;
    }

    private static Finding missingOrMismatched(ToolMatcher matcher, int t, int from) {
        String name = matcher.name(t);
        int byName = matcher.firstByName(t, from);
        if (byName < 0) {
            byName = matcher.firstByName(t, 0);
        }
        if (byName >= 0) {
            String message = "no call to " + name + " has the expected arguments";
            return new Finding(new Problem(Kind.ARGUMENTS_MISMATCH, "$.expectedTools[" + t + "].arguments", matcher.expectedArguments(t),
                matcher.foundArguments(byName), message, "Compare the arguments the agent sent with the expected arguments",
                matcher.schemaProblems(t, byName)), message, false);
        }
        int observed = matcher.calls.size();
        String message = name + " was not called";
        return new Finding(new Problem(Kind.MISSING_CALL, "$.expectedTools[" + t + "]", "a call to " + name,
            observed == 0 ? "no tool calls" : observed + " tool " + plural(observed, "call", "calls") + ", none to " + name, message,
            "Check the agent calls " + name + ", and that every one of its model calls carries the run value", null), message, false);
    }

    private static void counts(ToolMatcher matcher, Order order, List<Finding> findings) {
        boolean[] reported = matcher.reportedByOrder != null ? matcher.reportedByOrder : new boolean[matcher.tools.size()];
        for (int t = 0; t < matcher.tools.size(); t++) {
            ExpectedTool tool = matcher.tools.get(t);
            int min = tool.getMinCalls();
            Integer max = tool.getMaxCalls();
            // IN_ORDER has already found one matching call of every tool it requires
            boolean checkMin = order == Order.ANY_ORDER ? min >= 1 : min > 1;
            if (!checkMin && max == null) {
                continue;
            }
            int count = matcher.count(t);
            String name = matcher.name(t);
            if (checkMin && count < min && !reported[t]) {
                if (count == 0) {
                    findings.add(missingOrMismatched(matcher, t, 0));
                } else {
                    findings.add(new Finding(new Problem(Kind.TOO_FEW_CALLS, "$.expectedTools[" + t + "].minCalls", "at least " + min, String.valueOf(count),
                        name + " was called " + count + " " + plural(count, "time", "times"),
                        "Check the agent calls " + name + " often enough", null),
                        name + " was called " + count + " of at least " + min + " times", false));
                }
            }
            if (max != null && count > max) {
                String message = max == 0
                    ? name + " must not be called, but was called " + count + " " + plural(count, "time", "times")
                    : name + " was called " + count + " times";
                findings.add(new Finding(new Problem(Kind.TOO_MANY_CALLS, "$.expectedTools[" + t + "].maxCalls", "at most " + max, String.valueOf(count),
                    message, max == 0 ? "Check why the agent calls " + name : "Check why the agent repeats " + name, null),
                    max == 0 ? message : name + " was called " + count + " of at most " + max + " times", true));
            }
        }
    }

    // --- cost ---

    static final class Priced {
        // the least and the most the call can have cost; low null when its model has no price, high null when unbounded
        BigDecimal low;
        BigDecimal high;
        String model;
        String reasonWithoutUsage;
        String hint;
        String unbounded;
        long inputTokens;
        long outputTokens;
    }

    private Outcome costOutcome(Evidence evidence, List<Gap> sharedGaps, UnaryOperator<String> scrub) {
        AgentRunVerification verification = evidence.verification;
        List<Gap> gaps = new ArrayList<>();
        for (Gap gap : sharedGaps) {
            if (gap.cost) {
                gaps.add(gap);
            }
        }
        BigDecimal low = BigDecimal.ZERO;
        BigDecimal high = BigDecimal.ZERO;
        int withoutUsage = 0;
        String withoutUsageReason = null;
        String withoutUsageHint = null;
        Set<String> unpriced = new LinkedHashSet<>();
        Set<String> unpricedOnly = new LinkedHashSet<>();
        String unbounded = null;
        List<Exchange> priced = new ArrayList<>(evidence.calls);
        priced.addAll(evidence.costOnly);
        boolean anyPriced = false;
        for (Exchange call : priced) {
            Priced price = price(call, verification.getModel());
            call.price = price;
            if (price.reasonWithoutUsage != null) {
                withoutUsage++;
                if (withoutUsageReason == null) {
                    withoutUsageReason = price.reasonWithoutUsage;
                    withoutUsageHint = call.generates ? price.hint : FILTER_HINT;
                }
            } else if (price.low == null) {
                String model = price.model == null ? "an unnamed model" : price.model;
                unpriced.add(model);
                if (!call.generates) {
                    unpricedOnly.add(model);
                }
            } else {
                anyPriced = true;
                low = low.add(price.low);
                if (price.high == null) {
                    unbounded = unbounded != null ? unbounded : price.unbounded;
                } else {
                    high = high.add(price.high);
                }
            }
        }
        boolean complete = withoutUsage == 0 && unpriced.isEmpty() && unbounded == null && gaps.isEmpty();
        evidence.costLowUsd = anyPriced ? low : null;
        evidence.costHighUsd = complete ? high : null;
        evidence.priced = anyPriced;
        if (withoutUsage > 0) {
            gaps.add(new Gap(withoutUsage + " of " + priced.size() + " model calls have no token usage recorded: " + withoutUsageReason, withoutUsageHint, ToolEffect.NONE, true));
        }
        if (!unpriced.isEmpty()) {
            gaps.add(new Gap("no price is known for " + String.join(", ", unpriced),
                unpricedOnly.isEmpty() ? "Name a model with a known price in model, to price every call as that model" : FILTER_HINT,
                ToolEffect.NONE, true));
        }
        if (unbounded != null) {
            gaps.add(new Gap("the cost has no upper bound: " + unbounded, "Check the run's cost on the provider's bill, or serve it at list-priced rates", ToolEffect.NONE, true));
        }
        Outcome outcome = new Outcome();
        BigDecimal max = verification.getMaxCostUsd();
        if (max == null) {
            return outcome;
        }
        String budget = AgentRunVerdict.formatBudget(max);
        if (low.compareTo(max) > 0) {
            // what was seen already costs more: missing calls, usage or rates can only add to it
            String cost = AgentRunVerdict.formatCostAbove(low, max);
            String atLeast = !complete || low.compareTo(high) < 0 ? "at least " : "";
            outcome.result = Result.FAIL;
            outcome.problems.add(new Problem(Kind.OVER_BUDGET, "$.maxCostUsd", "at most " + budget, atLeast + cost,
                priced.size() + " model " + plural(priced.size(), "call costs", "calls cost") + " " + atLeast + cost + " USD",
                "Look for repeated model calls with explainAgentRun", null));
            outcome.headlines.add("cost " + atLeast + cost + " USD exceeds " + budget + " USD");
            return outcome;
        }
        if (gaps.isEmpty() && high.compareTo(max) > 0) {
            gaps.add(new Gap("the cost is between " + AgentRunVerdict.formatCost(low, false) + " and " + AgentRunVerdict.formatCost(high, true)
                + " USD, because cached and cache-write tokens are not priced exactly, and the budget is " + budget + " USD",
                "Set a budget the highest estimate stays within, or check the run's cost on the provider's bill", ToolEffect.NONE, true));
        }
        if (!gaps.isEmpty()) {
            outcome.result = Result.INCONCLUSIVE;
            for (Gap gap : gaps) {
                outcome.problems.add(scrubbed(gap.problem("$.maxCostUsd"), scrub));
                outcome.headlines.add("inconclusive: " + gap.message);
            }
        } else {
            outcome.result = Result.PASS;
            outcome.passSummary = (low.compareTo(high) < 0 ? "cost at most " : "cost ") + AgentRunVerdict.formatCostWithin(high, max) + " of " + budget + " USD";
        }
        return outcome;
    }

    private static Priced price(Exchange call, String modelOverride) {
        Priced priced = new Priced();
        HttpResponse response = call.response;
        if (response == null && call.failed()) {
            // a mocked stream that failed before its first byte sent nothing a provider could bill
            priced.low = BigDecimal.ZERO;
            priced.high = BigDecimal.ZERO;
            return priced;
        }
        if (response == null) {
            priced.reasonWithoutUsage = LlmResponseToolCalls.notRecordedReason(call.streamedBy);
            priced.hint = call.streamedBy != null ? "Serve the run's model calls without streaming to check its cost" : READ_HINT;
            return priced;
        }
        String cut = LlmResponseToolCalls.cutShort(response);
        if (cut != null) {
            priced.reasonWithoutUsage = cut;
            priced.hint = READ_HINT;
            return priced;
        }
        Integer status = response.getStatusCode();
        if (status != null && status >= 400) {
            // a failed call is not billed; its body is an error, whatever it holds
            priced.low = BigDecimal.ZERO;
            priced.high = BigDecimal.ZERO;
            return priced;
        }
        Optional<LlmClient> client = call.provider != null ? LlmClientRegistry.getInstance().lookup(call.provider) : Optional.empty();
        if (!client.isPresent()) {
            priced.reasonWithoutUsage = "no reader for " + call.provider + " usage";
            priced.hint = "Name the provider";
            return priced;
        }
        Usage usage = null;
        String responseModel = null;
        try {
            Completion completion = client.get().parseCompletionResponse(response);
            if (completion != null && hasTokens(completion.getUsage())) {
                usage = completion.getUsage();
                responseModel = completion.getModel();
            }
        } catch (RuntimeException notOneDocument) {
            usage = null;
        }
        if (usage == null) {
            LlmStreamUsageScanner scanner = new LlmStreamUsageScanner();
            scanner.accept(response.getBodyAsRawBytes());
            if (scanner.usage() != null && !scanner.finalUsageSeen()) {
                priced.reasonWithoutUsage = "a stream ended before its final usage event";
                priced.hint = READ_HINT;
                return priced;
            }
            Usage streamed = scanner.usage() != null ? client.get().parseUsage(scanner.usage()) : null;
            if (!hasTokens(streamed)) {
                priced.reasonWithoutUsage = "a response reports no token usage";
                priced.hint = scanner.streamed() && isOpenAiChatFamily(call.provider)
                    ? "Set stream_options.include_usage to true in the agent's streamed requests"
                    : READ_HINT;
                return priced;
            }
            usage = streamed;
            responseModel = scanner.model();
        }
        String model = modelOverride != null ? modelOverride : model(call, responseModel);
        priced.model = model;
        boolean vertexAi = call.forwarded ? call.forwardedTo != null && LlmProviderSniffer.isVertexAiHost(null, call.forwardedTo)
            : LlmProviderSniffer.isVertexAiEndpoint(call.request);
        // a Claude call is priced as the Anthropic API's, flat above 200K for some models, only when it was sent there
        boolean offFirstPartyApi = call.provider == Provider.ANTHROPIC ? vertexAi || !anthropicApi(call) : vertexAi;
        priced.inputTokens = tokens(usage.getInputTokens());
        priced.outputTokens = tokens(usage.getOutputTokens());
        LlmPricing.CostRange range = LlmPricing.costRangeUsd(call.provider, model, offFirstPartyApi,
            priced.inputTokens, priced.outputTokens, tokens(usage.getCachedInputTokens()), tokens(usage.getCacheCreationTokens()));
        if (range == null) {
            return priced;
        }
        priced.low = range.getLow();
        priced.high = range.getHigh();
        priced.unbounded = range.getUnboundedReason() != null ? range.getUnboundedReason() : range.getApproximateReason();
        if (range.getApproximateReason() != null) {
            priced.high = null;
        }
        LlmResponseToolCalls.Result facts = call.responseCalls;
        String regional = regionalEndpoint(call, model);
        if (priced.high != null && call.premiumOption != null) {
            priced.high = null;
            priced.unbounded = "model call " + call.number + " asked for " + call.premiumOption + ", billed above the price table's rates";
        } else if (priced.high != null && regional != null) {
            priced.high = null;
            priced.unbounded = regional;
        }
        if (facts != null && priced.high != null) {
            String tier = facts.serviceTier == null ? null : facts.serviceTier.toLowerCase(Locale.ROOT);
            if (facts.unknownShape != null) {
                priced.high = null;
                priced.unbounded = "model call " + call.number + "'s response holds " + facts.unknownShape + ", which may carry a fee the price table does not hold";
            } else if (facts.toolFees != null) {
                priced.high = null;
                priced.unbounded = facts.toolFees;
            } else if ("flex".equals(tier) || "batch".equals(tier)) {
                // billed below list price, at a discount the price table does not hold
                priced.low = BigDecimal.ZERO;
            } else if (tier != null && !STANDARD_TIERS.contains(tier)) {
                priced.high = null;
                priced.unbounded = "model call " + call.number + " was served at the " + facts.serviceTier + " service tier, whose rates the price table does not hold";
            }
        }
        return priced;
    }

    // the service tiers billed at list price
    private static final Set<String> STANDARD_TIERS = Set.of("default", "standard", "on_demand");

    // Claude 4.5 and later, which Bedrock and Vertex AI bill 10% higher on regional and multi-region endpoints
    private static final Pattern REGIONAL_PREMIUM_MODEL = Pattern.compile("claude-(?:(?:opus|sonnet|haiku)-4-[5-9]|[a-z]+-[5-9])");

    // the APIs whose own hosts bill at the price table's list rates, and the wire API each speaks
    private static final Map<String, Set<Provider>> FIRST_PARTY_HOSTS = Map.of(
        "api.openai.com", EnumSet.of(Provider.OPENAI, Provider.OPENAI_RESPONSES),
        "api.anthropic.com", EnumSet.of(Provider.ANTHROPIC),
        "generativelanguage.googleapis.com", EnumSet.of(Provider.GEMINI),
        "api.mistral.ai", EnumSet.of(Provider.MISTRAL),
        "api.x.ai", EnumSet.of(Provider.XAI),
        "api.deepseek.com", EnumSet.of(Provider.DEEPSEEK),
        "api.groq.com", EnumSet.of(Provider.GROQ));

    /**
     * Why a call may cost more than the table's rates because of the endpoint that served it, or null when the
     * endpoint is known and bills at those rates: a mocked call is priced as the wire API it speaks, and a forwarded
     * call only when its entry names a host whose prices the table holds.
     */
    private static String regionalEndpoint(Exchange call, String model) {
        if (call.forwarded) {
            return forwardedEndpoint(call, model);
        }
        String path = call.request.getPath() != null ? call.request.getPath().getValue().toLowerCase(Locale.ROOT) : "";
        String host = LlmProviderSniffer.requestHost(call.request);
        if (call.provider == Provider.AZURE_OPENAI || (host != null && host.endsWith(".azure.com"))
            || ((call.provider == Provider.OPENAI || call.provider == Provider.OPENAI_RESPONSES) && path.startsWith("/openai/"))) {
            return "model call " + call.number + " was sent to Azure, which bills data zone and regional deployments above the global rates the price table holds, "
                + "and the request does not say which deployment served it";
        }
        String id = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (!REGIONAL_PREMIUM_MODEL.matcher(id).find()) {
            return null;
        }
        // the path keeps the inference profile's geography, which the priced model id drops
        if (call.provider == Provider.BEDROCK && !path.contains("global.") && !id.contains("global.")) {
            return "model call " + call.number + " used a Bedrock model id without the global. prefix, whose regional rates the price table does not hold";
        }
        if (call.provider == Provider.ANTHROPIC && LlmProviderSniffer.isVertexAiEndpoint(call.request)) {
            return path.contains("/locations/global/") ? null
                : "model call " + call.number + " used a Vertex AI location other than global, whose regional rates the price table does not hold";
        }
        if (call.provider == Provider.ANTHROPIC && !anthropicApi(call)) {
            return "model call " + call.number + " was sent to a path other than the Anthropic API's /v1/messages, Vertex AI's or Bedrock's, "
                + "so whether a regional endpoint billed it above the price table's rates is not known";
        }
        return null;
    }

    private static String forwardedEndpoint(Exchange call, String model) {
        String host = call.forwardedTo;
        String sentTo = "model call " + call.number + " was forwarded to " + host;
        if (host == null) {
            return "model call " + call.number + " was forwarded, and its log entry does not say to which host, so its price is not known";
        }
        if (host.endsWith(".azure.com")) {
            return sentTo + ", and Azure bills data zone and regional deployments above the global rates the price table holds, without saying which served it";
        }
        Set<Provider> speaks = FIRST_PARTY_HOSTS.get(host);
        if (speaks != null) {
            return speaks.contains(call.provider) ? null : sentTo + ", which does not serve the " + call.provider + " API the price table priced it as";
        }
        String path = call.request.getPath() != null ? call.request.getPath().getValue().toLowerCase(Locale.ROOT) : "";
        String id = model == null ? "" : model.toLowerCase(Locale.ROOT);
        boolean premium = REGIONAL_PREMIUM_MODEL.matcher(id).find();
        if (LlmProviderSniffer.isVertexAiHost(null, host)) {
            // a regional host, or a location the path names, is billed above the global endpoint for Claude 4.5 and later
            boolean global = host.equals("aiplatform.googleapis.com") && (!path.contains("/locations/") || path.contains("/locations/global/"));
            return !premium || global ? null : sentTo + ", a Vertex AI endpoint other than global, whose regional rates the price table does not hold";
        }
        if (LlmProviderSniffer.isBedrockHost(host) && call.provider == Provider.BEDROCK) {
            return !premium || path.contains("global.") || id.contains("global.") ? null
                : sentTo + " with a Bedrock model id without the global. prefix, whose regional rates the price table does not hold";
        }
        if (call.provider == Provider.OLLAMA && LOOPBACK.contains(host)) {
            return null;
        }
        return sentTo + ", which is not an API whose prices MockServer holds (the OpenAI, Anthropic, Gemini, Mistral, xAI, DeepSeek or Groq API, "
            + "Vertex AI or Bedrock), so a gateway or deployment there may bill differently";
    }

    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    // the Anthropic API itself: its host, or its /v1/messages path at the root of a host that is not another cloud's
    private static boolean anthropicApi(Exchange call) {
        if (call.forwarded) {
            return "api.anthropic.com".equals(call.forwardedTo);
        }
        String host = LlmProviderSniffer.requestHost(call.request);
        if ("api.anthropic.com".equals(host)) {
            return true;
        }
        String path = call.request.getPath() != null ? call.request.getPath().getValue().toLowerCase(Locale.ROOT) : "";
        return path.startsWith("/v1/messages") && (host == null || !host.endsWith(".azure.com")) && !LlmProviderSniffer.isVertexAiEndpoint(call.request);
    }

    private static long tokens(Integer count) {
        return count != null && count > 0 ? count : 0;
    }

    private static boolean hasTokens(Usage usage) {
        return usage != null && (usage.getInputTokens() != null || usage.getOutputTokens() != null);
    }

    private static boolean isOpenAiChatFamily(Provider provider) {
        if (provider == null) {
            return false;
        }
        switch (provider) {
            case OPENAI:
            case AZURE_OPENAI:
            case MISTRAL:
            case XAI:
            case DEEPSEEK:
            case GROQ:
            case OPENROUTER:
            case ORCAROUTER:
                return true;
            default:
                return false;
        }
    }

    private static String model(Exchange call, String responseModel) {
        if (call.requestModel != null) {
            return call.requestModel;
        }
        String path = call.request.getPath() != null ? call.request.getPath().getValue() : null;
        String model = LlmProviderSniffer.extractGeminiModelFromPath(path);
        if (model == null && call.provider == Provider.BEDROCK) {
            model = LlmProviderSniffer.extractBedrockModelFromPath(path);
        }
        return model != null ? model : responseModel;
    }

    // --- the verdict ---

    private AgentRunVerdict combine(Evidence evidence, List<Outcome> outcomes, UnaryOperator<String> scrub) {
        Result result = Result.PASS;
        for (Outcome outcome : outcomes) {
            if (outcome.result == Result.FAIL) {
                result = Result.FAIL;
            } else if (outcome.result == Result.INCONCLUSIVE && result == Result.PASS) {
                result = Result.INCONCLUSIVE;
            }
        }
        List<Problem> problems = new ArrayList<>();
        List<String> headlines = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        // the outcomes that decided the result first; each lists its gaps before its findings when inconclusive
        for (int pass = 0; pass < 2; pass++) {
            for (Outcome outcome : outcomes) {
                if ((outcome.result == result) != (pass == 0)) {
                    continue;
                }
                for (int i = 0; i < outcome.problems.size(); i++) {
                    Problem problem = outcome.problems.get(i);
                    if (problem.getKind() == Kind.INCOMPLETE_EVIDENCE && !seen.add(problem.getMessage())) {
                        continue;
                    }
                    problems.add(problem);
                    headlines.add(outcome.headlines.get(i));
                }
            }
        }
        String summary;
        if (result == Result.PASS) {
            List<String> parts = new ArrayList<>();
            for (Outcome outcome : outcomes) {
                if (outcome.passSummary != null && !outcome.passSummary.isEmpty()) {
                    parts.add(outcome.passSummary);
                }
            }
            summary = String.join("; ", parts);
        } else {
            summary = scrub.apply(headlines.get(0));
            if (problems.size() > 1) {
                summary += " (and " + (problems.size() - 1) + " more " + plural(problems.size() - 1, "problem", "problems") + ")";
            }
        }
        return verdict(evidence, result, summary, problems, scrub);
    }

    private AgentRunVerdict runNotFound(Evidence evidence, String message, String hint, List<Gap> gaps, UnaryOperator<String> scrub) {
        List<Problem> problems = new ArrayList<>();
        AgentRunSelector run = evidence.verification.getRun();
        problems.add(new Problem(Kind.RUN_NOT_FOUND, "$.run", run != null ? "requests carrying " + scrub.apply(run.toString()) : "recorded requests",
            evidence.exchanges.size() + " " + plural(evidence.exchanges.size(), "request", "requests"), message, scrub.apply(hint), null));
        for (Gap gap : gaps) {
            problems.add(scrubbed(gap.problem("$.run"), scrub));
        }
        return verdict(evidence, Result.FAIL, message, problems, scrub);
    }

    private AgentRunVerdict tooLarge(Evidence evidence, String message, UnaryOperator<String> scrub) {
        List<Problem> problems = new ArrayList<>();
        problems.add(new Problem(Kind.INCOMPLETE_EVIDENCE, "$.run", null, null, message,
            "Give each run its own value, or filter the run's model calls by path", null));
        return verdict(evidence, Result.INCONCLUSIVE, "inconclusive: " + message, problems, scrub);
    }

    private static AgentRunVerdict verdict(Evidence evidence, Result result, String summary, List<Problem> problems, UnaryOperator<String> scrub) {
        // each part was masked and shortened; a message composed of parts is shortened again
        List<Problem> listed = new ArrayList<>();
        for (Problem problem : problems.subList(0, Math.min(problems.size(), MAX_PROBLEMS))) {
            listed.add(new Problem(problem.getKind(), problem.getLocation(), cap(problem.getExpected()), cap(problem.getFound()),
                cap(problem.getMessage()), cap(problem.getHint()), problem.getSchemaProblems()));
        }
        String finalSummary = cap(summary);
        if (problems.size() > MAX_PROBLEMS) {
            finalSummary = SchemaProblems.shorten(summary, MAX_VALUE_CHARACTERS - 60 - ELLIPSIS.length()) + "; " + (problems.size() - MAX_PROBLEMS) + " more problems are not listed";
        }
        List<String> toolCalls = new ArrayList<>();
        for (ToolUse call : evidence.observed) {
            if (toolCalls.size() == MAX_LISTED_CALLS) {
                break;
            }
            toolCalls.add(scrub.apply(call.getName()));
        }
        AgentRunVerdict.Observed observed = new AgentRunVerdict.Observed(evidence.calls.size(), evidence.observed.size(), toolCalls,
            evidence.costLowUsd, evidence.costHighUsd, evidence.priced ? LlmPricing.PRICE_SOURCE : null, evidence.priced ? LlmPricing.PRICES_AS_OF : null);
        AgentRunSelector run = evidence.verification.getRun();
        return new AgentRunVerdict(result, run != null ? run.toJson(OBJECT_MAPPER, scrub) : null, finalSummary, observed, listed);
    }

    private static Problem scrubbed(Problem problem, UnaryOperator<String> scrub) {
        return new Problem(problem.getKind(), problem.getLocation(), scrub.apply(problem.getExpected()), scrub.apply(problem.getFound()),
            scrub.apply(problem.getMessage()), scrub.apply(problem.getHint()), problem.getSchemaProblems());
    }

    // --- masking ---

    /**
     * Masks, in this order: the credential values the run's requests and responses carry where {@link FixtureRedactor}
     * masks them (and the configured body fields), then credential shapes, then shortens to
     * {@value #MAX_VALUE_CHARACTERS} characters; masking before shortening, so a cut can never expose part of a secret.
     */
    private UnaryOperator<String> scrubber(List<Exchange> exchanges) {
        List<RequestDefinition> requests = new ArrayList<>();
        List<HttpResponse> responses = new ArrayList<>();
        for (Exchange exchange : exchanges) {
            requests.add(exchange.request);
            if (exchange.response != null) {
                responses.add(exchange.response);
            }
        }
        UnaryOperator<String> mask = masker(configuration, requests, responses);
        return text -> text == null ? null : SchemaProblems.shorten(mask.apply(text), MAX_VALUE_CHARACTERS - ELLIPSIS.length());
    }

    /**
     * Masks the credential values these requests and responses carry where {@link FixtureRedactor} masks them (and the
     * configured body fields), then credential shapes; shared by every agent-run check that shows recorded text.
     */
    static UnaryOperator<String> masker(Configuration configuration, List<RequestDefinition> requests, List<HttpResponse> responses) {
        List<String> bodyFields = FixtureRedactor.parseBodyRedactFields(configuration.fixtureBodyRedactFields());
        FixtureRedactor redactor = bodyFields.isEmpty() ? new FixtureRedactor() : new FixtureRedactor(FixtureRedactor.defaultSensitiveHeaders(), bodyFields);
        SensitiveValueMatcher sensitive = SensitiveValueMatcher.of(redactor.sensitiveValues(requests, responses));
        return text -> text == null ? null : LlmOptimisationBriefRenderer.maskSecrets(sensitive.scrub(text));
    }

    private static UnaryOperator<String> identityScrub() {
        return text -> text == null ? null : SchemaProblems.shorten(LlmOptimisationBriefRenderer.maskSecrets(text), MAX_VALUE_CHARACTERS - ELLIPSIS.length());
    }

    private static String cap(String text) {
        return text == null ? null : SchemaProblems.shorten(text, MAX_VALUE_CHARACTERS - ELLIPSIS.length());
    }

    private static long length(byte[] bytes) {
        return bytes != null ? bytes.length : 0;
    }

    private static String plural(long count, String one, String many) {
        return count == 1 ? one : many;
    }
}
