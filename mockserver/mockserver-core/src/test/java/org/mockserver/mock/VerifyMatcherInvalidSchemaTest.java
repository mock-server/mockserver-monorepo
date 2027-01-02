package org.mockserver.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
 * A verification whose request matcher holds a schema that cannot be compiled is refused as a 400 naming the
 * problem, not failed as a 406 (or, for a count of zero, passed) as if the requests had been counted.
 */
public class VerifyMatcherInvalidSchemaTest {

    private static final String INVALID_XML_SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"a\" type=\"xs:nope\"/></xs:schema>";
    private static final String XML_PROBLEM = "XML schema is invalid: line 1, column 93: cannot find \"xs:nope\", the XML Schema namespace has nothing of that name (src-resolve.4.2)";
    private static final String TAIL = NEW_LINE + "fix: correct it and send the request again"
        + NEW_LINE + "kind: INVALID_REQUEST" + NEW_LINE + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_REQUEST";

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private final Configuration configuration = configuration().logLevel(Level.INFO);
    private final MockServerLogger mockServerLogger = new MockServerLogger(configuration, VerifyMatcherInvalidSchemaTest.class);
    private HttpState httpState;

    @Before
    public void setUp() {
        httpState = new HttpState(configuration, mockServerLogger, new Scheduler(configuration, mockServerLogger, true));
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setLogLevel(Level.INFO).setHttpRequest(request("/a").withBody("<a/>")));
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

    private HttpResponse answer(String path, ObjectNode body) throws Exception {
        HttpRequest request = request("/mockserver/" + path).withMethod("PUT").withBody(objectMapper.writeValueAsString(body));
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        try {
            httpState.handle(request, responseWriter, false);
        } catch (Throwable throwable) {
            ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
        }
        return responseWriter.response;
    }

    private ObjectNode matching(String type, String schema) {
        ObjectNode json = objectMapper.createObjectNode();
        json.put("path", "/a").putObject("body").put("type", type).put(type.equals("XML_SCHEMA") ? "xmlSchema" : "jsonSchema", schema);
        return json;
    }

    private ObjectNode verification(ObjectNode httpRequest, int atMost) {
        ObjectNode verification = objectMapper.createObjectNode();
        verification.set("httpRequest", httpRequest);
        verification.putObject("times").put("atMost", atMost);
        return verification;
    }

    @Test
    public void shouldRefuseAVerificationWhoseXmlSchemaDoesNotCompile() throws Exception {
        for (int atMost : new int[]{0, 5}) {
            HttpResponse response = answer("verify", verification(matching("XML_SCHEMA", INVALID_XML_SCHEMA), atMost));

            // atMost 0 used to pass, as a matcher that could not be built matched nothing
            assertThat("atMost " + atMost, response.getStatusCode(), is(400));
            assertThat("atMost " + atMost, response.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequest.body: " + XML_PROBLEM + TAIL));
        }
    }

    @Test
    public void shouldRefuseAVerificationWhoseJsonSchemaDoesNotCompile() throws Exception {
        HttpResponse response = answer("verify", verification(matching("JSON_SCHEMA", "{\"type\": \"string\", \"pattern\": \"[a-\"}"), 1));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("invalid request matcher, so nothing was verified: $.httpRequest.body: JSON schema $.pattern: "));
        assertThat(response.getBodyAsString(), containsString(NEW_LINE + "kind: INVALID_REQUEST"));
    }

    @Test
    public void shouldRefuseAVerificationSequenceNamingTheStepWhoseSchemaDoesNotCompile() throws Exception {
        ObjectNode sequence = objectMapper.createObjectNode();
        ArrayNode steps = sequence.putArray("httpRequests");
        steps.addObject().put("path", "/a");
        steps.add(matching("XML_SCHEMA", INVALID_XML_SCHEMA));

        HttpResponse response = answer("verifySequence", sequence);

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequests[1].body: " + XML_PROBLEM + TAIL));
    }

    private static final String NOT_A_TYPE = "JSON schema $.type: \"objekt\" is not a JSON Schema type, use one of array, boolean, integer, null, number, object, string";
    private static final String NOT_AN_OBJECT = "a JSON schema must be an object, or a path to a .json file; true and false are not supported here";

    @Test
    public void shouldRefuseAVerificationWhoseJsonSchemaNeverMatchesAsSavingAnExpectationDoes() throws Exception {
        for (int atMost : new int[]{0, 5}) {
            HttpResponse response = answer("verify", verification(matching("JSON_SCHEMA", "{\"type\": \"objekt\"}"), atMost));

            // atMost 0 used to pass, as a schema with no such type matched nothing
            assertThat("atMost " + atMost, response.getStatusCode(), is(400));
            assertThat("atMost " + atMost, response.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequest.body: " + NOT_A_TYPE + TAIL));
        }
    }

    @Test
    public void shouldLocateANeverMatchingSchemaInTheJsonAnswer() throws Exception {
        HttpRequest request = request("/mockserver/verify").withMethod("PUT").withHeader("Accept", "application/json")
            .withBody(objectMapper.writeValueAsString(verification(matching("JSON_SCHEMA", "{\"type\": \"objekt\"}"), 0)));
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        try {
            httpState.handle(request, responseWriter, false);
        } catch (Throwable throwable) {
            ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
        }

        assertThat(responseWriter.response.getStatusCode(), is(400));
        com.fasterxml.jackson.databind.JsonNode problem = objectMapper.readTree(responseWriter.response.getBodyAsString()).get("problems").get(0);
        assertThat(problem.get("kind").asText(), is("SCHEMA_INVALID"));
        assertThat(problem.get("location").asText(), is("$.httpRequest.body"));
        assertThat(problem.get("pointer").asText(), is("/httpRequest/body"));
        assertThat(problem.get("message").asText(), is(NOT_A_TYPE));
    }

    @Test
    public void shouldRefuseAVerificationWhoseJsonSchemaRefersToNothing() throws Exception {
        HttpResponse response = answer("verify", verification(matching("JSON_SCHEMA", "{\"$ref\": \"#/definitions/missing\"}"), 0));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequest.body: JSON schema $.$ref: \"#/definitions/missing\" does not resolve to anything in the schema, so matching is undecided for every request" + TAIL));
    }

    @Test
    public void shouldRefuseAVerificationWhoseHeaderSchemaNeverMatches() throws Exception {
        ObjectNode httpRequest = objectMapper.createObjectNode().put("path", "/a");
        httpRequest.putObject("headers").putArray("X-Id").addObject().putObject("schema").put("$ref", "#/definitions/id");

        HttpResponse response = answer("verify", verification(httpRequest, 0));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequest.headers[\"X-Id\"]: schema $.$ref: \"#/definitions/id\" does not resolve to anything in the schema, so matching is undecided for every request" + TAIL));
    }

    @Test
    public void shouldRefuseAVerificationSequenceNamingTheStepWhoseSchemaNeverMatches() throws Exception {
        ObjectNode sequence = objectMapper.createObjectNode();
        ArrayNode steps = sequence.putArray("httpRequests");
        steps.addObject().put("path", "/a");
        steps.add(matching("JSON_SCHEMA", "{\"type\": \"objekt\"}"));

        HttpResponse response = answer("verifySequence", sequence);

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequests[1].body: " + NOT_A_TYPE + TAIL));
    }

    @Test
    public void shouldStillCountWithANeverMatchingSchemaARequestCanMatchWithout() throws Exception {
        // a negated request matcher matches every request its schema does not, as saving an expectation with it only warns
        ObjectNode negated = matching("JSON_SCHEMA", "{\"type\": \"objekt\"}").put("not", true);

        assertThat(answer("verify", verification(negated, 0)).getStatusCode(), is(406));
    }

    @Test
    public void shouldSayABooleanJsonSchemaIsNotSupported() throws Exception {
        for (boolean schema : new boolean[]{true, false}) {
            ObjectNode httpRequest = objectMapper.createObjectNode().put("path", "/a");
            httpRequest.putObject("body").put("type", "JSON_SCHEMA").put("jsonSchema", schema);

            HttpResponse verified = answer("verify", verification(httpRequest, 0));
            assertThat("jsonSchema " + schema, verified.getStatusCode(), is(400));
            assertThat("jsonSchema " + schema, verified.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequest.body: " + NOT_AN_OBJECT + TAIL));

            ObjectNode sequence = objectMapper.createObjectNode();
            sequence.putArray("httpRequests").add(httpRequest);
            HttpResponse sequenced = answer("verifySequence", sequence);
            assertThat("jsonSchema " + schema, sequenced.getStatusCode(), is(400));
            assertThat("jsonSchema " + schema, sequenced.getBodyAsString(), is("invalid request matcher, so nothing was verified: $.httpRequests[0].body: " + NOT_AN_OBJECT + TAIL));
        }
    }

    @Test
    public void shouldStillCountWithAUsableMatcher() throws Exception {
        ObjectNode usable = objectMapper.createObjectNode().put("path", "/a");

        assertThat(answer("verify", verification(usable, 5)).getStatusCode(), is(202));
        assertThat(answer("verify", verification(usable, 0)).getStatusCode(), is(406));
    }
}
