package org.mockserver.inprocess;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.ExpectationSchemaCheck;
import org.mockserver.model.HttpRequest;
import org.slf4j.event.Level;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;

/**
 * An upsert, like {@code PUT /mockserver/expectation}, saves none of its expectations when a schema in one of them
 * cannot work.
 */
public class InProcessMockServerInvalidSchemaUpsertTest {

    private InProcessMockServer mockServer;

    @Before
    public void start() {
        mockServer = new InProcessMockServer(configuration().logLevel(Level.WARN));
    }

    @After
    public void close() {
        if (mockServer != null) {
            mockServer.close();
        }
    }

    @Test
    public void shouldSaveNoneOfAnUpsertWhenOneSchemaIsInvalid() {
        Expectation good = expectation("good", request("/good"));
        Expectation bad = expectation("bad", request("/bad").withBody(jsonSchema("{\"type\": \"integr\"}")));

        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class, () -> mockServer.upsert(good, bad)).getMessage();

        assertThat(message, containsString("invalid schema in expectation bad, so none of the 2 expectations in this request was saved"));
        assertThat(mockServer.handle(request("/good")).getStatusCode(), is(404));
    }

    @Test
    public void shouldSaveAnUpsertWhoseSchemasAreValid() {
        Expectation good = expectation("good", request("/good"));
        Expectation schema = expectation("schema", request("/schema").withBody(jsonSchema("{\"type\": \"integer\"}")));

        assertThat(mockServer.upsert(good, schema), hasSize(2));
        assertThat(mockServer.handle(request("/good")).getStatusCode(), is(200));
    }

    private static Expectation expectation(String id, HttpRequest request) {
        return new Expectation(request).withId(id).thenRespond(response("ok"));
    }
}
