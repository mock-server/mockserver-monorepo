package org.mockserver.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ControlPlaneFailureResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;
import org.slf4j.event.Level;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;

/**
 * A clear or retrieve whose request matcher holds a schema that cannot be compiled is answered 400 with what is wrong
 * with it, whether it filters the log or the expectations, and clears nothing.
 */
public class LogMatcherInvalidSchemaTest {

    private static final String INVALID_XML_SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"a\" type=\"xs:nope\"/></xs:schema>";
    private static final String XML_PROBLEM = "$.body: XML schema is invalid: line 1, column 93: cannot find \"xs:nope\", the XML Schema namespace has nothing of that name (src-resolve.4.2)";
    private static final String TAIL = NEW_LINE + "kind: INVALID_REQUEST" + NEW_LINE + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_REQUEST";

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private final Configuration configuration = configuration().logLevel(Level.INFO);
    private final MockServerLogger mockServerLogger = new MockServerLogger(configuration, LogMatcherInvalidSchemaTest.class);
    private HttpState httpState;

    @Before
    public void setUp() {
        httpState = new HttpState(configuration, mockServerLogger, new Scheduler(configuration, mockServerLogger, true));
    }

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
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

    private HttpResponse answer(HttpRequest request) {
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        try {
            httpState.handle(request, responseWriter, false);
        } catch (Throwable throwable) {
            ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
        }
        return responseWriter.response;
    }

    private String matching(String type, String schema) throws Exception {
        ObjectNode json = objectMapper.createObjectNode();
        json.put("path", "/a").putObject("body").put("type", type).put(type.equals("XML_SCHEMA") ? "xmlSchema" : "jsonSchema", schema);
        return objectMapper.writeValueAsString(json);
    }

    private HttpRequest control(String path, String type, String body) {
        HttpRequest request = request("/mockserver/" + path).withMethod("PUT").withBody(body);
        return type == null ? request : request.withQueryStringParameter("type", type);
    }

    private void recordRequest() {
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setLogLevel(Level.INFO).setHttpRequest(request("/a").withBody("<a/>")));
    }

    private int recordedRequests() throws Exception {
        HttpResponse response = answer(control("retrieve", "requests", ""));
        return objectMapper.readTree(response.getBodyAsString()).size();
    }

    @Test
    public void shouldAnswer400ForEachLogClearAndRetrieveAsForExpectations() throws Exception {
        recordRequest();
        String body = matching("XML_SCHEMA", INVALID_XML_SCHEMA);
        String cleared = "invalid request matcher, so nothing was cleared: " + XML_PROBLEM + NEW_LINE + "fix: correct it and send the request again" + TAIL;
        String retrieved = cleared.replace("nothing was cleared", "nothing was retrieved");

        for (String type : new String[]{"log", "all", null, "expectations"}) {
            HttpResponse response = answer(control("clear", type, body));
            assertThat("clear type=" + type, response.getStatusCode(), is(400));
            assertThat("clear type=" + type, response.getBodyAsString(), is(cleared));
        }
        for (String type : new String[]{"requests", "request_responses", "recorded_expectations", "logs", "active_expectations"}) {
            HttpResponse response = answer(control("retrieve", type, body));
            assertThat("retrieve type=" + type, response.getStatusCode(), is(400));
            assertThat("retrieve type=" + type, response.getBodyAsString(), is(retrieved));
        }
        assertThat("a refused clear leaves the log as it was", recordedRequests(), is(1));
    }

    @Test
    public void shouldAnswer400ForEachRetrieveFormatOfRequests() throws Exception {
        String body = matching("XML_SCHEMA", INVALID_XML_SCHEMA);
        for (String format : new String[]{"json", "java", "log_entries", "har", "curl"}) {
            HttpResponse response = answer(control("retrieve", "requests", body).withQueryStringParameter("format", format));
            assertThat("format=" + format, response.getStatusCode(), is(400));
            assertThat("format=" + format, response.getBodyAsString(), containsString(XML_PROBLEM));
        }
    }

    @Test
    public void shouldAnswer400ForAJsonSchemaThatIsNotASchema() throws Exception {
        String body = matching("JSON_SCHEMA", "not a schema");
        for (String[] call : new String[][]{{"clear", "log"}, {"retrieve", "logs"}, {"retrieve", "requests"}, {"clear", "expectations"}}) {
            HttpResponse response = answer(control(call[0], call[1], body));
            assertThat(call[0] + " type=" + call[1], response.getStatusCode(), is(400));
            assertThat(call[0] + " type=" + call[1], response.getBodyAsString(), containsString(": $.body: a JSON schema must be an object, or a path to a .json file; true and false are not supported here" + NEW_LINE));
            assertThat(call[0] + " type=" + call[1], response.getBodyAsString(), containsString(TAIL));
        }
    }

    @Test
    public void shouldAnswer400ForAJsonSchemaThatDoesNotCompile() throws Exception {
        String body = matching("JSON_SCHEMA", "{\"type\": \"string\", \"pattern\": \"[a-\"}");
        for (String[] call : new String[][]{{"clear", "log"}, {"retrieve", "logs"}, {"retrieve", "active_expectations"}}) {
            HttpResponse response = answer(control(call[0], call[1], body));
            assertThat(call[0] + " type=" + call[1], response.getStatusCode(), is(400));
            assertThat(call[0] + " type=" + call[1], response.getBodyAsString(), containsString("$.body: JSON schema $.pattern: "));
        }
    }
}
