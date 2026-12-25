package org.mockserver.inprocess;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.Headers;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.KeyMatchStyle;
import org.mockserver.model.ParameterStyle;
import org.mockserver.model.Parameters;
import org.mockserver.model.RequestDefinition;
import org.mockserver.serialization.ExpectationSerializer;
import org.slf4j.event.Level;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.UPDATED_EXPECTATION;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.model.Parameter.param;

/**
 * An upsert by id that changes only a parameter's {@code style} or a collection's {@code keyMatchStyle} must replace
 * the stored expectation: the new version is the one that matches, and the one retrieve returns. Both fields are left
 * out of model equality, which matching uses, so an upsert that compared expectations by equality alone dropped them.
 */
public class InProcessMockServerDefinitionUpsertTest {

    private static final String ID = "definition-upsert";

    private final ExpectationSerializer expectationSerializer = new ExpectationSerializer(new MockServerLogger());
    private InProcessMockServer mockServer;

    @Before
    public void start() {
        mockServer = new InProcessMockServer(configuration().logLevel(Level.INFO));
    }

    @After
    public void close() {
        if (mockServer != null) {
            mockServer.close();
        }
    }

    @Test
    public void shouldApplyUpsertThatChangesOnlyAQueryParameterStyle() {
        mockServer.upsert(expectation(request("/query-style").withQueryStringParameters(param(string("ids").withStyle(ParameterStyle.FORM), "1", "2"))));
        assertThat(statusCode(request("/query-style").withQueryStringParameter("ids", "1,2")), is(200));
        assertThat(statusCode(request("/query-style").withQueryStringParameter("ids", "1|2")), is(404));

        mockServer.upsert(expectation(request("/query-style").withQueryStringParameters(param(string("ids").withStyle(ParameterStyle.PIPE_DELIMITED), "1", "2"))));

        assertThat(statusCode(request("/query-style").withQueryStringParameter("ids", "1|2")), is(200));
        assertThat(statusCode(request("/query-style").withQueryStringParameter("ids", "1,2")), is(404));
        assertThat(retrieved().getQueryStringParameters().getEntries().get(0).getName().getParameterStyle(), is(ParameterStyle.PIPE_DELIMITED));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldApplyUpsertThatChangesOnlyAPathParameterStyle() {
        mockServer.upsert(expectation(request("/path-style/{id}").withPathParameters(param(string("id").withStyle(ParameterStyle.SIMPLE), "1", "2"))));
        assertThat(statusCode(request("/path-style/1,2")), is(200));
        assertThat(statusCode(request("/path-style/1.2")), is(404));

        mockServer.upsert(expectation(request("/path-style/{id}").withPathParameters(param(string("id").withStyle(ParameterStyle.LABEL_EXPLODED), "1", "2"))));

        assertThat(statusCode(request("/path-style/1.2")), is(200));
        assertThat(retrieved().getPathParameters().getEntries().get(0).getName().getParameterStyle(), is(ParameterStyle.LABEL_EXPLODED));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldApplyUpsertThatChangesOnlyAHeaderStyle() {
        mockServer.upsert(expectation(request("/header-style").withHeaders(header(string("x-ids").withStyle(ParameterStyle.SIMPLE), string("1")))));

        mockServer.upsert(expectation(request("/header-style").withHeaders(header(string("x-ids").withStyle(ParameterStyle.SIMPLE_EXPLODED), string("1")))));

        assertThat(statusCode(request("/header-style").withHeader("x-ids", "1")), is(200));
        assertThat(retrieved().getHeaders().getEntries().get(0).getName().getParameterStyle(), is(ParameterStyle.SIMPLE_EXPLODED));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldApplyUpsertThatChangesOnlyTheQueryParameterKeyMatchStyle() {
        mockServer.upsert(expectation(request("/query-keys").withQueryStringParameters(queryParameters(KeyMatchStyle.SUB_SET))));
        assertThat(statusCode(request("/query-keys").withQueryStringParameter("ids", "a", "b")), is(200));

        mockServer.upsert(expectation(request("/query-keys").withQueryStringParameters(queryParameters(KeyMatchStyle.MATCHING_KEY))));

        assertThat(statusCode(request("/query-keys").withQueryStringParameter("ids", "a", "b")), is(404));
        assertThat(statusCode(request("/query-keys").withQueryStringParameter("ids", "a")), is(200));
        assertThat(retrieved().getQueryStringParameters().getKeyMatchStyle(), is(KeyMatchStyle.MATCHING_KEY));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldApplyUpsertThatChangesOnlyTheHeaderKeyMatchStyle() {
        mockServer.upsert(expectation(request("/header-keys").withHeaders(headers(KeyMatchStyle.MATCHING_KEY))));
        assertThat(statusCode(request("/header-keys").withHeader("x-id", "a", "b")), is(404));

        mockServer.upsert(expectation(request("/header-keys").withHeaders(headers(KeyMatchStyle.SUB_SET))));

        assertThat(statusCode(request("/header-keys").withHeader("x-id", "a", "b")), is(200));
        assertThat(retrieved().getHeaders().getKeyMatchStyle(), is(KeyMatchStyle.SUB_SET));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldApplyUpsertThatChangesOnlyThePathParameterKeyMatchStyle() {
        mockServer.upsert(expectation(request("/path-keys/{id}").withPathParameters(pathParameters(KeyMatchStyle.SUB_SET))));
        assertThat(statusCode(request("/path-keys/a,b")), is(200));

        mockServer.upsert(expectation(request("/path-keys/{id}").withPathParameters(pathParameters(KeyMatchStyle.MATCHING_KEY))));

        assertThat(statusCode(request("/path-keys/a,b")), is(404));
        assertThat(statusCode(request("/path-keys/a")), is(200));
        assertThat(retrieved().getPathParameters().getKeyMatchStyle(), is(KeyMatchStyle.MATCHING_KEY));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldTreatAnIdenticalReUpsertAsANoOp() {
        mockServer.upsert(expectation(request("/identical").withQueryStringParameters(queryParameters(KeyMatchStyle.MATCHING_KEY))));

        mockServer.upsert(expectation(request("/identical").withQueryStringParameters(queryParameters(KeyMatchStyle.MATCHING_KEY))));

        assertThat(updatedLogEntries(), is(0L));
        assertThat(statusCode(request("/identical").withQueryStringParameter("ids", "a")), is(200));
    }

    private static Expectation expectation(HttpRequest request) {
        return new Expectation(request).withId(ID).thenRespond(response("matched"));
    }

    private static Parameters queryParameters(KeyMatchStyle keyMatchStyle) {
        Parameters parameters = new Parameters(param("ids", "a"));
        parameters.withKeyMatchStyle(keyMatchStyle);
        return parameters;
    }

    private static Parameters pathParameters(KeyMatchStyle keyMatchStyle) {
        Parameters parameters = new Parameters(param(string("id").withStyle(ParameterStyle.SIMPLE), "a"));
        parameters.withKeyMatchStyle(keyMatchStyle);
        return parameters;
    }

    private static Headers headers(KeyMatchStyle keyMatchStyle) {
        Headers headers = new Headers(header("x-id", "a"));
        headers.withKeyMatchStyle(keyMatchStyle);
        return headers;
    }

    private int statusCode(HttpRequest request) {
        return mockServer.handle(request).getStatusCode();
    }

    private HttpRequest retrieved() {
        String body = mockServer.getHttpState().retrieve(request("/mockserver/retrieve")
            .withMethod("PUT")
            .withQueryStringParameter("type", "active_expectations")).getBodyAsString();
        Expectation[] expectations = expectationSerializer.deserializeArray(body, false);
        assertThat(expectations.length, is(1));
        return (HttpRequest) expectations[0].getHttpRequest();
    }

    private long updatedLogEntries() {
        CompletableFuture<List<LogEntry>> entries = new CompletableFuture<>();
        mockServer.getHttpState().getMockServerLog().retrieveMessageLogEntries((RequestDefinition) null, entries::complete);
        try {
            return entries.get(60, SECONDS).stream().filter(entry -> entry.getType() == UPDATED_EXPECTATION).count();
        } catch (Exception e) {
            throw new AssertionError("log retrieval did not complete", e);
        }
    }
}
