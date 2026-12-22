package org.mockserver.mock;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.StructuredOutputTemplate;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause;
import org.mockserver.model.Completion;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.Provider;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ExpectationSerializer;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.CompletionGeneration.generation;
import static org.mockserver.model.HttpLlmResponse.llmResponse;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.LogNormal.logNormal;

/**
 * Creating a {@code completion.generate} expectation with an {@code outputSchema} through the
 * control plane ({@code PUT /mockserver/expectation}) or in Java ({@code add}, {@code update}): the template is
 * built at creation and an unusable schema is refused there.
 */
public class HttpStateLlmGenerateOutputSchemaTest {

    private static final String ANSWER_SCHEMA = "{\\\"type\\\":\\\"object\\\",\\\"properties\\\":{\\\"answer\\\":{\\\"type\\\":\\\"string\\\"}},\\\"required\\\":[\\\"answer\\\"]}";

    private final Configuration configuration = configuration();
    private ScheduledExecutorService executor;
    private HttpState httpState;

    @Before
    public void createHttpState() {
        Scheduler scheduler = mock(Scheduler.class);
        executor = Executors.newScheduledThreadPool(1);
        when(scheduler.getExecutorService()).thenReturn(executor);
        httpState = new HttpState(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler);
    }

    @After
    public void stopHttpState() {
        httpState.stop();
        executor.shutdownNow();
    }

    private static final class CapturingResponseWriter extends ResponseWriter {
        private HttpResponse response;

        private CapturingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
        }
    }

    private static HttpRequest putExpectationRequest(String outputSchemaJsonString) {
        return request("/mockserver/expectation").withMethod("PUT").withBody(
            "{\"id\":\"llm-generate\",\"httpRequest\":{\"path\":\"/v1/chat/completions\"},"
                + "\"httpLlmResponse\":{\"provider\":\"OPENAI\",\"completion\":{"
                + "\"outputSchema\":\"" + outputSchemaJsonString + "\","
                + "\"generate\":{\"outputTokens\":{\"median\":50}}}}}");
    }

    private HttpResponse putExpectation(String outputSchemaJsonString) {
        CapturingResponseWriter writer = new CapturingResponseWriter();
        assertThat(httpState.handle(putExpectationRequest(outputSchemaJsonString), writer, false), is(true));
        return writer.response;
    }

    /** The control plane's rejection, which the server layer returns as a 400 with this message. */
    private String rejectionOf(String outputSchemaJsonString) {
        return assertThrows(IllegalArgumentException.class,
            () -> httpState.handle(putExpectationRequest(outputSchemaJsonString), new CapturingResponseWriter(), false)).getMessage();
    }

    @Test
    public void shouldCreateExpectationWithTemplateBuiltAtCreation() {
        HttpResponse response = putExpectation(ANSWER_SCHEMA);

        assertThat(response.getStatusCode(), is(201));
        Expectation stored = httpState.firstMatchingExpectation(request("/v1/chat/completions"));
        assertThat(stored.getHttpLlmResponse().getCompletion().structuredOutputTemplate(), notNullValue());
    }

    @Test
    public void shouldRejectSchemaThatIsNotSelfContained() {
        assertThat(rejectionOf("{\\\"$ref\\\":\\\"https://example.com/answer.json\\\"}"),
            containsString("outputSchema must be self-contained"));
        assertThat(httpState.firstMatchingExpectation(request("/v1/chat/completions")), is(nullValue()));
    }

    @Test
    public void shouldRejectSchemaWithNoPaddableField() {
        assertThat(rejectionOf("{\\\"type\\\":\\\"object\\\",\\\"properties\\\":{\\\"answer\\\":"
                + "{\\\"type\\\":\\\"string\\\",\\\"pattern\\\":\\\"^(?!the ).*\\\"}},\\\"required\\\":[\\\"answer\\\"]}"),
            containsString("/answer (pattern)"));
    }

    @Test
    public void shouldPrepareAnExpectationAddedInProcess() {
        Completion completion = completion()
            .withOutputSchema(ANSWER_SCHEMA.replace("\\", ""))
            .withGenerate(generation().withOutputTokens(logNormal().withMedian(20.0)));

        httpState.add(new Expectation(request("/v1/messages")).thenRespondWithLlm(llmResponse().withProvider(Provider.ANTHROPIC).withCompletion(completion)));

        assertThat(completion.structuredOutputTemplate(), notNullValue());
    }

    @Test
    public void shouldRefuseAnUnusableSchemaAddedInProcess() {
        Expectation expectation = new Expectation(request("/v1/messages")).thenRespondWithLlm(llmResponse()
            .withProvider(Provider.ANTHROPIC)
            .withCompletion(completion()
                .withOutputSchema("{\"type\":\"integer\"}")
                .withGenerate(generation().withOutputTokens(logNormal().withMedian(20.0)))));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> httpState.add(expectation));

        assertThat(e.getMessage(), containsString("no string field"));
    }

    private static Expectation generating(String outputSchema) {
        return new Expectation(request("/v1/messages")).thenRespondWithLlm(llmResponse()
            .withProvider(Provider.ANTHROPIC)
            .withCompletion(completion()
                .withOutputSchema(outputSchema)
                .withGenerate(generation().withOutputTokens(logNormal().withMedian(20.0)))));
    }

    private static final Cause INITIALIZER = new Cause("org.example.Initializer", Cause.Type.CLASS_INITIALISER);

    @Test
    public void shouldPrepareAnExpectationLoadedByUpdate() {
        Expectation expectation = generating(ANSWER_SCHEMA.replace("\\", ""));

        httpState.getRequestMatchers().update(new Expectation[]{expectation}, INITIALIZER);

        Expectation stored = httpState.firstMatchingExpectation(request("/v1/messages"));
        assertThat(stored.getHttpLlmResponse().getCompletion().structuredOutputTemplate(), notNullValue());
    }

    @Test
    public void shouldRefuseAnUnusableSchemaLoadedByUpdate() {
        Expectation[] expectations = {generating("{\"type\":\"integer\"}")};

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> httpState.getRequestMatchers().update(expectations, INITIALIZER));

        assertThat(e.getMessage(), containsString("no string field"));
        assertThat(httpState.firstMatchingExpectation(request("/v1/messages")), is(nullValue()));
    }

    @Test(timeout = 10_000)
    public void shouldRejectSchemaWhosePatternsTakeTooLongToCheck() {
        assertThat(rejectionOf("{\\\"type\\\":\\\"object\\\",\\\"properties\\\":{\\\"answer\\\":{\\\"type\\\":\\\"string\\\"},"
                + "\\\"p\\\":{\\\"type\\\":\\\"string\\\",\\\"pattern\\\":\\\"^([a-z]{1,100}){200}$\\\"}},\\\"required\\\":[\\\"answer\\\",\\\"p\\\"]}"),
            containsString("its patterns take too long to check"));
        assertThat(httpState.firstMatchingExpectation(request("/v1/chat/completions")), is(nullValue()));
    }

    private static String slowPatternSchema(int maxRepeat) {
        return "{\\\"type\\\":\\\"object\\\",\\\"properties\\\":{\\\"answer\\\":{\\\"type\\\":\\\"string\\\"},"
            + "\\\"p\\\":{\\\"type\\\":\\\"string\\\",\\\"pattern\\\":\\\"^([a-z]{1," + maxRepeat + "}){200}$\\\"}},\\\"required\\\":[\\\"answer\\\",\\\"p\\\"]}";
    }

    private static String generatingEntry(String outputSchemaJsonString) {
        return "{\"httpRequest\":{\"path\":\"/v1/chat/completions\"},\"httpLlmResponse\":{\"provider\":\"OPENAI\",\"completion\":{"
            + "\"outputSchema\":\"" + outputSchemaJsonString + "\",\"generate\":{\"outputTokens\":{\"median\":20}}}}}";
    }

    @Test(timeout = 30_000)
    public void shouldShareOneTemplateBuildBudgetAcrossARequest() {
        StringBuilder body = new StringBuilder("[");
        for (int i = 0; i < 40; i++) {
            body.append(i == 0 ? "" : ",").append(generatingEntry(slowPatternSchema(100)))
                .append(",").append(generatingEntry(slowPatternSchema(101 + i)));
        }
        body.append("]");
        long started = System.nanoTime();

        String message = assertThrows(IllegalArgumentException.class, () -> httpState.handle(
            request("/mockserver/expectation").withMethod("PUT").withBody(body.toString()), new CapturingResponseWriter(), false)).getMessage();

        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        // without the budget each of the 40 variants takes at least 250 ms of matching
        assertThat("took " + elapsedMillis + " ms", elapsedMillis < 8_000, is(true));
        assertThat(message, containsString("its patterns take too long to check"));
        assertThat(message, containsString("for building outputSchema templates in one request ran out"));
        assertThat(httpState.firstMatchingExpectation(request("/v1/chat/completions")), is(nullValue()));
    }

    @Test
    public void shouldCountTheTemplateTowardsTheExpectationsHeapEstimate() {
        String schema = "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"minLength\":590000,\"maxLength\":590000}},"
            + "\"required\":[\"answer\"]}";
        Expectation without = generating(ANSWER_SCHEMA.replace("\\", ""));
        Expectation with = generating(schema);

        httpState.add(without);
        httpState.add(with);

        long template = with.getHttpLlmResponse().getCompletion().structuredOutputTemplate().estimatedHeapSize();
        assertThat("template " + template, template > 2 * 590_000, is(true));
        assertThat("with " + with.estimatedHeapSize() + " without " + without.estimatedHeapSize(), with.estimatedHeapSize() - without.estimatedHeapSize() > 1_000_000, is(true));
    }

    @Test(timeout = 30_000)
    public void shouldNotCountTimeOutsideTemplateBuildsAgainstTheRequestBudget() {
        ExpectationSerializer serializer = new ExpectationSerializer(new MockServerLogger());
        String entry = "[" + generatingEntry(ANSWER_SCHEMA.replace("answer", "slowStep")) + "]";

        Expectation[] expectations = StructuredOutputTemplate.withBuildBudget(() -> {
            // stands in for a slow step of the same request, such as fetching a spec URL
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500);
            while (System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            return serializer.deserializeArray(entry, false);
        });

        assertThat(expectations.length, is(1));
        assertThat(expectations[0].getHttpLlmResponse().getCompletion().structuredOutputTemplate(), notNullValue());
    }

    @Test(timeout = 120_000)
    public void shouldNotBudgetLoadersOutsideTheControlPlane() {
        // enough distinct schemas that building them all takes well over one request's budget
        int count = 800;
        Expectation[] expectations = new Expectation[count];
        StringBuilder file = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            expectations[i] = generating(ANSWER_SCHEMA.replace("\\", "").replace("answer", "answer" + i));
            file.append(i == 0 ? "" : ",").append(generatingEntry(ANSWER_SCHEMA.replace("answer", "fileAnswer" + i)));
        }
        file.append("]");

        httpState.getRequestMatchers().update(expectations, INITIALIZER);
        Expectation[] loaded = new ExpectationSerializer(new MockServerLogger())
            .deserializeArrayDroppingInvalidEntries(file.toString(), (entry, deserialised) -> deserialised, (entry, errors) -> {
                throw new AssertionError(entry + ": " + errors);
            });

        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(count));
        assertThat(loaded.length, is(count));
    }
}
