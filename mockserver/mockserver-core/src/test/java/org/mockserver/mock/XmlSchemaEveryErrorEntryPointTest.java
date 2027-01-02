package org.mockserver.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ControlPlaneFailureResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;
import org.slf4j.event.Level;

import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.NO_MATCH_RESPONSE;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause.API;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.XmlSchemaBody.xmlSchema;

/**
 * Every surface that shows the whole difference text lists every error of an XML body, not only the first that
 * decided the match: explain, explainUnmatched, debugMismatch, and the closest match both when it is scanned again
 * and when it is replayed from its memo. An invalid XML schema is answered 400 with what is wrong with it.
 */
public class XmlSchemaEveryErrorEntryPointTest {

    private static final String SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">"
        + "<xs:element name=\"order\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"id\" type=\"xs:int\"/>"
        + "<xs:element name=\"qty\" type=\"xs:int\"/>"
        + "</xs:sequence></xs:complexType></xs:element></xs:schema>";
    private static final String TWO_ERRORS = "<order><id>x</id><qty>y</qty></order>";
    private static final String EVERY_ERROR = "2 errors:";
    private static final String FIRST_ERROR_ONLY = "there may be more";

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private final Configuration configuration = configuration().logLevel(Level.INFO);
    private final MockServerLogger mockServerLogger = new MockServerLogger(configuration, XmlSchemaEveryErrorEntryPointTest.class);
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

    private static HttpRequest twoErrors() {
        return request().withMethod("POST").withPath("/order").withBody(TWO_ERRORS);
    }

    private static Expectation xmlSchemaExpectation() {
        return new Expectation(request().withMethod("POST").withPath("/order").withBody(xmlSchema(SCHEMA))).withId("xml").thenRespond(response());
    }

    private void recordUnmatched(String correlationId, HttpRequest received) {
        long arrival = httpState.getRequestMatchers().lastModifiedEpochMillis() + 1;
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setLogLevel(Level.INFO).setCorrelationId(correlationId).setEpochTime(arrival).setHttpRequest(received));
        httpState.log(new LogEntry().setType(NO_MATCH_RESPONSE).setLogLevel(Level.INFO).setCorrelationId(correlationId).setEpochTime(arrival)
            .setHttpRequest(received).setHttpResponse(response().withStatusCode(404)));
    }

    @Test
    public void explainShouldListEveryError() throws Exception {
        httpState.add(xmlSchemaExpectation());
        recordUnmatched("c1", twoErrors());

        HttpRequest explain = request("/mockserver/explain").withMethod("PUT").withQueryStringParameter("correlationId", "c1");
        long deadline = System.currentTimeMillis() + 5000;
        HttpResponse response = httpState.explain(explain);
        while (response.getStatusCode() == 404 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            response = httpState.explain(explain);
        }

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(200));
        String body = objectMapper.readTree(response.getBodyAsString()).path("skippedExpectations").get(0).path("differences").path("body").toString();
        assertThat(body, containsString(EVERY_ERROR));
        assertThat(body, not(containsString(FIRST_ERROR_ONLY)));
    }

    @Test
    public void explainUnmatchedShouldListEveryError() throws Exception {
        httpState.add(xmlSchemaExpectation());
        recordUnmatched("c2", twoErrors());

        String body = "";
        long deadline = System.currentTimeMillis() + 5000;
        while (!body.contains("errors") && System.currentTimeMillis() < deadline) {
            HttpResponse response = httpState.explainUnmatched(request().withMethod("PUT").withBody("{\"limit\":10}"));
            assertThat(response.getBodyAsString(), response.getStatusCode(), is(200));
            body = response.getBodyAsString();
            Thread.sleep(20);
        }

        assertThat(body, containsString(EVERY_ERROR));
        assertThat(body, not(containsString(FIRST_ERROR_ONLY)));
    }

    @Test
    public void debugMismatchShouldListEveryError() throws Exception {
        httpState.add(xmlSchemaExpectation());

        HttpResponse response = httpState.debugMismatch(request().withMethod("PUT").withPath("/mockserver/debugMismatch")
            .withBody(objectMapper.writeValueAsString(objectMapper.createObjectNode().put("method", "POST").put("path", "/order").put("body", TWO_ERRORS))));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(200));
        JsonNode result = objectMapper.readTree(response.getBodyAsString()).path("results").get(0);
        assertThat(result.toString(), containsString(EVERY_ERROR));
        assertThat(result.toString(), not(containsString(FIRST_ERROR_ONLY)));
    }

    private RequestMatchers requestMatchers(Expectation... expectations) {
        RequestMatchers requestMatchers = new RequestMatchers(configuration, mockServerLogger, mock(Scheduler.class), mock(WebSocketClientRegistry.class));
        for (Expectation expectation : expectations) {
            requestMatchers.add(expectation, API);
        }
        return requestMatchers;
    }

    private static String bodyDifference(RequestMatchers.ClosestMatchHint hint) {
        return hint.getDifferences().get(MatchDifference.Field.BODY).get(0);
    }

    @Test
    public void closestMatchScannedAgainShouldListEveryError() {
        RequestMatchers requestMatchers = requestMatchers(xmlSchemaExpectation());

        assertThat(bodyDifference(requestMatchers.findClosestMatchHint(twoErrors(), false)), containsString(FIRST_ERROR_ONLY));
        assertThat("the memo says to scan every expectation again", requestMatchers.closestMatchMemoShapeForTesting("POST", "/order"), is(new int[]{-1, -1}));
        String again = bodyDifference(requestMatchers.findClosestMatchHint(twoErrors(), true));

        assertThat(requestMatchers.closestMatchMemoHitsForTesting(), is(1L));
        assertThat(again, containsString(EVERY_ERROR));
        assertThat(again, not(containsString(FIRST_ERROR_ONLY)));
    }

    @Test
    public void closestMatchReplayedFromItsMemoShouldListEveryError() {
        RequestMatchers requestMatchers = requestMatchers(
            xmlSchemaExpectation(),
            new Expectation(request().withMethod("POST").withPath("/elsewhere")).withId("path").thenRespond(response())
        );

        assertThat(bodyDifference(requestMatchers.findClosestMatchHint(twoErrors(), false)), containsString(FIRST_ERROR_ONLY));
        assertThat("the memo keeps the path non-match and re-checks the XML expectation", requestMatchers.closestMatchMemoShapeForTesting("POST", "/order"), is(new int[]{1, 1}));
        String replayed = bodyDifference(requestMatchers.findClosestMatchHint(twoErrors(), true));

        assertThat(requestMatchers.closestMatchMemoHitsForTesting(), is(1L));
        assertThat(replayed, containsString(EVERY_ERROR));
        assertThat(replayed, not(containsString(FIRST_ERROR_ONLY)));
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

    private static final String INVALID_SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"a\" type=\"xs:nope\"/></xs:schema>";
    private static final String HOUSE_TAIL = "fix: correct it and send the request again" + NEW_LINE
        + "kind: INVALID_REQUEST" + NEW_LINE + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_REQUEST";
    private static final String INVALID_SCHEMA_ANSWER = "the XML schema is invalid, 1 error:" + NEW_LINE
        + " - line 1, column 93: cannot find \"xs:nope\", the XML Schema namespace has nothing of that name (src-resolve.4.2)";

    private String requestMatching(String xmlSchema) throws Exception {
        ObjectNode json = objectMapper.createObjectNode();
        json.put("path", "/a").putObject("body").put("type", "XML_SCHEMA").put("xmlSchema", xmlSchema);
        return objectMapper.writeValueAsString(json);
    }

    private String expectationMatching(String xmlSchema) throws Exception {
        ObjectNode json = objectMapper.createObjectNode();
        json.set("httpRequest", objectMapper.readTree(requestMatching(xmlSchema)));
        json.putObject("httpResponse").put("statusCode", 200);
        return objectMapper.writeValueAsString(json);
    }

    private HttpResponse answer(HttpRequest request) {
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        try {
            httpState.handle(request, responseWriter, false);
        } catch (Throwable throwable) {
            // as every frontend answers a control-plane request whose handling threw
            ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
        }
        return responseWriter.response;
    }

    @Test
    public void anInvalidXmlSchemaShouldBeAnswered400WithWhatIsWrongWithIt() throws Exception {
        HttpResponse response = answer(request("/mockserver/expectation").withMethod("PUT").withBody(expectationMatching(INVALID_SCHEMA)));

        // refused by the check made when an expectation is saved, which lists the same errors the matcher gives
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), startsWith("invalid schema in expectation "));
        assertThat(response.getBodyAsString(), containsString(", so it was not saved: $.httpRequest.body: XML schema is invalid: " + INVALID_SCHEMA_ANSWER.substring(INVALID_SCHEMA_ANSWER.indexOf(" - ") + 3) + NEW_LINE + "fix: correct each schema listed"));
        assertThat(response.getBodyAsString(), endsWith(NEW_LINE + "kind: INVALID_EXPECTATION" + NEW_LINE + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_EXPECTATION"));
    }

    @Test
    public void clearingByAnInvalidXmlSchemaShouldBeAnswered400WithWhatIsWrongWithIt() throws Exception {
        for (String type : new String[]{"expectations", "all", null}) {
            HttpRequest clear = request("/mockserver/clear").withMethod("PUT").withBody(requestMatching(INVALID_SCHEMA));
            if (type != null) {
                clear.withQueryStringParameter("type", type);
            }

            HttpResponse response = answer(clear);

            assertThat(type, response.getStatusCode(), is(400));
            assertThat(type, response.getBodyAsString(), is("invalid request matcher, so nothing was cleared: $.body: XML schema is invalid: "
                + INVALID_SCHEMA_ANSWER.substring(INVALID_SCHEMA_ANSWER.indexOf(" - ") + 3) + NEW_LINE + HOUSE_TAIL));
        }
    }

    @Test
    public void retrievingByAnInvalidXmlSchemaNamingAFormatShouldBeAnswered400WithWhatIsWrongWithIt() throws Exception {
        String schema = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"a\" type=\"xs:DateFormat\"/></xs:schema>";
        HttpResponse response = answer(request("/mockserver/retrieve").withMethod("PUT").withQueryStringParameter("type", "active_expectations").withBody(requestMatching(schema)));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), is("invalid request matcher, so nothing was retrieved: $.body: XML schema is invalid: "
                + "line 1, column 99: cannot find \"xs:DateFormat\", the XML Schema namespace has nothing of that name (src-resolve.4.2)" + NEW_LINE
                + HOUSE_TAIL));
    }

    @Test
    public void clearingAndRetrievingByAnInvalidXmlSchemaShouldKeepEachOfItsProblems() throws Exception {
        String schema = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"a\" type=\"xs:nope\"/><xs:elemnt name=\"b\"/></xs:schema>";
        for (HttpRequest request : new HttpRequest[]{
            request("/mockserver/retrieve").withMethod("PUT").withQueryStringParameter("type", "active_expectations").withBody(requestMatching(schema)),
            request("/mockserver/clear").withMethod("PUT").withBody(requestMatching(schema))
        }) {
            HttpResponse response = answer(request);

            String path = request.getPath().getValue();
            assertThat(path, response.getStatusCode(), is(400));
            String outcome = path.endsWith("clear") ? "nothing was cleared" : "nothing was retrieved";
            assertThat(path, response.getBodyAsString(), is("invalid request matcher, so " + outcome + ": 2 errors" + NEW_LINE
                + " - $.body: XML schema is invalid: line 1, column 93: cannot find \"xs:nope\", the XML Schema namespace has nothing of that name (src-resolve.4.2)" + NEW_LINE
                + " - $.body: XML schema is invalid: line 1, column 114: <xs:elemnt> is not allowed in <xs:schema>: it is unknown, misplaced or repeated (s4s-elt-invalid-content.1)" + NEW_LINE
                + "fix: correct each problem listed and send the request again" + NEW_LINE + HOUSE_TAIL.substring(HOUSE_TAIL.indexOf("kind: "))));
        }
    }

    @Test
    public void anXmlSchemaNestedTooDeeplyToCheckShouldBeAnswered400() throws Exception {
        StringBuilder schema = new StringBuilder("<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">");
        for (int i = 0; i < 5_000; i++) {
            schema.append("<xs:element name=\"e").append(i).append("\" type=\"xs:nope\"><xs:complexType><xs:sequence>");
        }
        schema.append("</xs:sequence></xs:complexType></xs:element>".repeat(5_000)).append("</xs:schema>");
        HttpRequest put = request("/mockserver/expectation").withMethod("PUT").withBody(expectationMatching(schema.toString()));
        AtomicReference<HttpResponse> response = new AtomicReference<>();

        // a small stack, so the depth that overflows it does not depend on the JVM's default
        Thread thread = new Thread(null, () -> response.set(answer(put)), "small-stack", 256 * 1024);
        thread.start();
        thread.join();

        assertThat(response.get().getStatusCode(), is(400));
        assertThat(response.get().getBodyAsString(), containsString(", so it was not saved: $.httpRequest.body: XML schema is invalid: it is nested too deeply to check: flatten it, for example by declaring the nested types as named top-level types" + NEW_LINE + "fix: correct each schema listed"));
    }
}
