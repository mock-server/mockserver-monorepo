package org.mockserver.serialization;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.MediaType;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonBody.json;

/**
 * A JSON body may hold text that is not JSON, such as a request recorded with a JSON content type, and a JSON body may
 * be {@code null}: both are written in a form that reads back as the same body. Every other JSON body is written as
 * before.
 */
public class JsonBodyNotJsonSerializationTest {

    private final MockServerLogger mockServerLogger = new MockServerLogger(JsonBodyNotJsonSerializationTest.class);
    private final ExpectationSerializer expectationSerializer = new ExpectationSerializer(mockServerLogger);
    private final HttpRequestSerializer requestSerializer = new HttpRequestSerializer(mockServerLogger);

    @Test
    public void shouldSaveAndRetrieveAnExpectationWhoseJsonBodyIsNotJson() {
        Expectation saved = expectationSerializer.deserialize("{\"httpRequest\": {\"path\": \"/a\", \"body\": {\"type\": \"JSON\", \"json\": \"not json\"}}, \"httpResponse\": {\"body\": \"hit\"}}");

        String json = expectationSerializer.serialize(saved);
        Expectation restored = expectationSerializer.deserialize(json);

        assertThat(json, containsString("\"type\" : \"JSON\""));
        assertThat(json, containsString("\"json\" : \"not json\""));
        assertThat(((HttpRequest) restored.getHttpRequest()).getBody(), is(((HttpRequest) saved.getHttpRequest()).getBody()));
        assertThat(expectationSerializer.serialize(restored), is(json));
    }

    @Test
    public void shouldRetrieveARecordedRequestWhoseJsonBodyIsNotJson() {
        HttpRequest recorded = request("/a").withBody(json("{\"unterminated\": ", MediaType.APPLICATION_JSON));

        String json = requestSerializer.serialize(recorded);

        assertThat(json, containsString("\"json\" : \"{\\\"unterminated\\\": \""));
        assertThat(requestSerializer.deserialize(json).getBody(), is(recorded.getBody()));
    }

    @Test
    public void shouldReadBackAJsonNullBodyAsItIsWritten() {
        HttpRequest recorded = request("/a").withBody(json("null", MediaType.parse("application/vnd.example+json")));

        String json = requestSerializer.serialize(recorded);

        assertThat(json, containsString("\"json\" : null"));
        assertThat(requestSerializer.deserialize(json).getBodyAsString(), is("null"));
    }
}
