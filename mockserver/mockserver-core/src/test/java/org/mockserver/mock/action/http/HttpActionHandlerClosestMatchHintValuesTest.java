package org.mockserver.mock.action.http;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.Arrays;
import java.util.Collection;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.Cookie.cookie;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.Parameter.param;

/**
 * The closest-match hint header goes to any data-plane caller, so it must name the closest expectation, the field
 * that did not match and the kind of mismatch, and never a value: neither one the expectation expects nor one the
 * request sent. Runs against real matching, with the log redaction settings both on and off, since they do not apply
 * to the header.
 */
@RunWith(Parameterized.class)
public class HttpActionHandlerClosestMatchHintValuesTest {

    private static final String HINT_HEADER = "x-mockserver-closest-match-hint";
    private static final String EXPECTED_MARKER = "EXPECTEDSECRET";
    private static final String REQUEST_MARKER = "REQUESTGUESS";

    @Parameterized.Parameters(name = "redaction settings on: {0}")
    public static Collection<Object[]> redactionSettings() {
        return Arrays.asList(new Object[]{false}, new Object[]{true});
    }

    private final boolean redactionSettingsOn;
    private Configuration configuration;
    private HttpState httpState;
    private HttpActionHandler actionHandler;

    public HttpActionHandlerClosestMatchHintValuesTest(boolean redactionSettingsOn) {
        this.redactionSettingsOn = redactionSettingsOn;
    }

    @Before
    public void createState() {
        configuration = configuration().logLevel(Level.INFO);
        if (redactionSettingsOn) {
            configuration.redactSecretsInLog(true).fixtureBodyRedactFields("password,api_key,token");
        }
        MockServerLogger mockServerLogger = new MockServerLogger(configuration, HttpActionHandlerClosestMatchHintValuesTest.class);
        httpState = new HttpState(configuration, mockServerLogger, new Scheduler(configuration, mockServerLogger, true));
        actionHandler = new HttpActionHandler(configuration, null, httpState, null, null);
        // added in this order, so each is first in serving order ahead of the one that is really closest
        httpState.add(new Expectation(request().withMethod("POST").withPath("/login")
            .withBody(json("{\"user\":\"admin\",\"password\":\"" + EXPECTED_MARKER + "-BODY\"}")))
            .withId("login").thenRespond(response("logged in")));
        httpState.add(new Expectation(request().withMethod("GET").withPath("/q")
            .withQueryStringParameter(param("api_key", EXPECTED_MARKER + "-QUERY")))
            .withId("query").thenRespond(response("queried")));
        httpState.add(new Expectation(request().withMethod("GET").withPath("/secure")
            .withHeader(header("x-api-key", EXPECTED_MARKER + "-HEADER")))
            .withId("header").thenRespond(response("secured")));
        httpState.add(new Expectation(request().withMethod("GET").withPath("/session")
            .withCookie(cookie("session", EXPECTED_MARKER + "-COOKIE")))
            .withId("cookie").thenRespond(response("in session")));
        httpState.add(new Expectation(request().withMethod("PUT").withPath("/token")
            .withBody("token=" + EXPECTED_MARKER + "-STRING"))
            .withId("string").thenRespond(response("tokenised")));
        httpState.add(new Expectation(request().withMethod("POST").withPath("/schema")
            .withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"apiKey\":{\"const\":\"" + EXPECTED_MARKER + "-SCHEMA\"}},\"required\":[\"apiKey\"]}")))
            .withId("schema").thenRespond(response("validated")));
    }

    @After
    public void stopState() {
        httpState.stop();
    }

    @Test
    public void shouldNameTheBodyFieldButNoValueOfAJsonBody() {
        assertThat(hintFor(request().withMethod("POST").withPath("/login")
                .withBody(json("{\"user\":\"admin\",\"password\":\"" + REQUEST_MARKER + "-BODY\"}"))),
            is("expectation login: body did not match (json mismatch)"));
    }

    @Test
    public void shouldNameTheQueryParametersButNoValue() {
        assertThat(hintFor(request().withMethod("GET").withPath("/q").withQueryStringParameter("api_key", REQUEST_MARKER + "-QUERY")),
            is("expectation query: queryParameters did not match (missing or different entry)"));
    }

    @Test
    public void shouldNameTheHeadersButNoValue() {
        assertThat(hintFor(request().withMethod("GET").withPath("/secure").withHeader("x-api-key", REQUEST_MARKER + "-HEADER")),
            is("expectation header: headers did not match (missing or different entry)"));
    }

    @Test
    public void shouldNameTheCookiesButNoValue() {
        assertThat(hintFor(request().withMethod("GET").withPath("/session").withCookie("session", REQUEST_MARKER + "-COOKIE")),
            is("expectation cookie: cookies did not match (missing or different entry)"));
    }

    @Test
    public void shouldNameTheBodyButNoValueOfAStringBody() {
        assertThat(hintFor(request().withMethod("PUT").withPath("/token").withBody("token=" + REQUEST_MARKER + "-STRING")),
            is("expectation string: body did not match (exact string mismatch)"));
    }

    @Test
    public void shouldNameTheBodyButNoValueOfAJsonSchemaFailure() {
        // the schema problem recorded for this difference holds the expected and the found value
        assertThat(hintFor(request().withMethod("POST").withPath("/schema").withBody(json("{\"apiKey\":\"" + REQUEST_MARKER + "-SCHEMA\"}"))),
            is("expectation schema: body did not match (json schema mismatch)"));
    }

    @Test
    public void shouldNameAnExpectationWhoseMethodAndPathMatchedOverOneEarlierInServingOrder() {
        // "login" is first in serving order and fails at its method; "header" got as far as its headers
        assertThat(hintFor(request().withMethod("GET").withPath("/secure")), is("expectation header: headers did not match (missing or different entry)"));
    }

    @Test
    public void shouldKeepControlCharactersOfAnExpectationIdOutOfTheHeader() {
        httpState.add(new Expectation(request().withMethod("DELETE").withPath("/crlf").withHeader("x-required", "yes"))
            .withId("crlf\r\nx-injected: yes").thenRespond(response("deleted")));

        assertThat(hintFor(request().withMethod("DELETE").withPath("/crlf")), is("expectation crlf  x-injected: yes: headers did not match (missing or different entry)"));
    }

    private String hintFor(HttpRequest request) {
        CapturingResponseWriter writer = new CapturingResponseWriter(configuration);
        actionHandler.processAction(request, writer, null, Set.of("localhost", "127.0.0.1"), false, true);
        assertThat(writer.response, is(notNullValue()));
        assertThat(writer.response.getStatusCode(), is(404));
        String hint = writer.response.getFirstHeader(HINT_HEADER);
        assertThat(hint, not(containsString(EXPECTED_MARKER)));
        assertThat(hint, not(containsString(REQUEST_MARKER)));
        assertThat(hint.length() <= 256, is(true));
        return hint;
    }

    private static final class CapturingResponseWriter extends ResponseWriter {
        private HttpResponse response;

        private CapturingResponseWriter(Configuration configuration) {
            super(configuration, new MockServerLogger(configuration, CapturingResponseWriter.class));
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
        }
    }
}
