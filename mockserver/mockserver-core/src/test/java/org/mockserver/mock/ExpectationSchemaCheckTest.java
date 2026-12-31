package org.mockserver.mock;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause;
import org.mockserver.model.*;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.AnyOfRequestDefinition.requestAnyOf;
import static org.mockserver.model.ConditionalRequestDefinition.requestIf;
import static org.mockserver.model.Cookie.schemaCookie;
import static org.mockserver.model.Header.schemaHeader;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.NottableOptionalString.optional;
import static org.mockserver.model.NottableSchemaString.notSchema;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.model.Parameter.schemaParam;
import static org.mockserver.model.XmlSchemaBody.xmlSchema;

/**
 * Saving an expectation refuses a request matcher whose own JSON Schema or XML Schema cannot work, on every route that
 * stores one: REST and the Java API are refused with a 400, and an initialisation file or persisted expectations skip
 * only that expectation with an ERROR. A schema that cannot match where a request can match without it, and any other
 * mistake, is saved with a WARN.
 */
public class ExpectationSchemaCheckTest {

    private static final String BAD_TYPE = "{\"type\": \"objct\", \"properties\": {\"id\": {\"type\": \"integer\"}}}";
    private static final String BAD_PATTERN = "{\"type\": \"string\", \"pattern\": \"([a-z\"}";
    private static final String DANGLING_REF = "{\"type\": \"string\", \"$ref\": \"#/definitions/missing\"}";
    private static final String INVALID_XSD = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">\n"
        + "  <xs:element name=\"id\" type=\"xs:nope\"/>\n"
        + "</xs:schema>";
    private static final String VALID_XSD = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">\n"
        + "  <xs:element name=\"id\" type=\"xs:int\"/>\n"
        + "</xs:schema>";

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final List<LogEntry> logged = Collections.synchronizedList(new ArrayList<>());
    private HttpState httpState;

    @After
    public void stop() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    private MockServerLogger capturingLogger() {
        return new MockServerLogger(configuration().logLevel("INFO"), ExpectationSchemaCheckTest.class) {
            @Override
            public void logEvent(LogEntry logEntry) {
                logged.add(logEntry);
            }
        };
    }

    private RequestMatchers requestMatchers() {
        MockServerLogger logger = capturingLogger();
        Configuration configuration = configuration();
        return new RequestMatchers(configuration, logger, new Scheduler(configuration, logger, true), new WebSocketClientRegistry(configuration, logger));
    }

    private HttpState httpState(Configuration configuration) {
        httpState = new HttpState(configuration, capturingLogger(), new Scheduler(configuration, new MockServerLogger(), true));
        return httpState;
    }

    private List<String> messages(Level level) {
        return logged.stream().filter(entry -> entry.getLogLevel() == level).map(LogEntry::getMessage).collect(Collectors.toList());
    }

    private static List<String> activeIds(RequestMatchers requestMatchers) {
        return requestMatchers.retrieveActiveExpectations(null).stream().map(Expectation::getId).collect(Collectors.toList());
    }

    private static Expectation expectation(String id, HttpRequest request) {
        return new Expectation(request).withId(id).thenRespond(response("ok"));
    }

    // whether the matcher an expectation builds matches the request, as it did before the check existed
    private static boolean matches(HttpRequest matcher, HttpRequest request) {
        return new org.mockserver.matchers.MatcherBuilder(configuration(), new MockServerLogger()).transformsToMatcher(new Expectation(matcher).withId("matches")).matches(request);
    }

    private static HttpRequest putExpectation(String json) {
        return request("/mockserver/expectation").withMethod("PUT").withBody(json);
    }

    private static final class CapturingResponseWriter extends ResponseWriter {
        private HttpResponse response;

        CapturingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
        }
    }

    @Test
    public void shouldRefuseAJsonSchemaBodyWithAnUnknownType() {
        RequestMatchers requestMatchers = requestMatchers();

        ExpectationSchemaCheck.InvalidSchemaException refused = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> requestMatchers.add(expectation("bad", request("/a").withBody(jsonSchema(BAD_TYPE))), Cause.API));

        assertThat(refused.getMessage(), is("invalid schema in expectation bad, so it was not saved: 1 error:\n"
            + " - httpRequest.body JSON schema $.type: \"objct\" is not a JSON Schema type, use one of array, boolean, integer, null, number, object, string"));
        assertThat(activeIds(requestMatchers), is(empty()));
    }

    @Test
    public void shouldRefuseEachKindOfInvalidSchemaNamingWhereItIs() {
        RequestMatchers requestMatchers = requestMatchers();

        assertThat(assertThrows(IllegalArgumentException.class,
                () -> requestMatchers.add(expectation("pattern", request("/a").withHeader(schemaHeader("X-Count", BAD_PATTERN))), Cause.API)).getMessage(),
            containsString(" - httpRequest.headers[\"X-Count\"] schema $.pattern: \"([a-z\" is not a valid regular expression: Unclosed character class near index 4"));
        assertThat(assertThrows(IllegalArgumentException.class,
                () -> requestMatchers.add(expectation("ref", request("/a").withQueryStringParameter(schemaParam("limit", DANGLING_REF))), Cause.API)).getMessage(),
            containsString(" - httpRequest.queryStringParameters[\"limit\"] schema $.$ref: \"#/definitions/missing\" does not resolve to anything in the schema, so matching is undecided for every request"));
        assertThat(assertThrows(IllegalArgumentException.class,
                () -> requestMatchers.add(expectation("cookie", request("/a").withCookie(schemaCookie("session", "{\"type\": \"strng\"}"))), Cause.API)).getMessage(),
            containsString(" - httpRequest.cookies[\"session\"] schema $.type: \"strng\" is not a JSON Schema type"));
        assertThat(assertThrows(IllegalArgumentException.class,
                () -> requestMatchers.add(expectation("xsd", request("/a").withBody(xmlSchema(INVALID_XSD))), Cause.API)).getMessage(),
            allOf(containsString(" - httpRequest.body XML schema is invalid: line 2, column "), containsString("xs:nope")));
        assertThat(activeIds(requestMatchers), is(empty()));
    }

    @Test
    public void shouldOnlyWarnAboutASchemaThatCannotMatchWhereARequestCanMatchWithoutIt() {
        String neverMatches = "{\"type\": \"integr\"}";
        HttpRequest[] matchers = {
            request("/a").withHeader(Header.header(string("x-id"), notSchema(neverMatches))),
            request("/a").withHeader(Header.header(optional("x-id"), schemaString(neverMatches))),
            request("/a").withHeaders(new Headers(Header.header(string("x-id"), schemaString(neverMatches), string("abc"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)),
            request("/a").withBody(Not.not(jsonSchema(neverMatches))),
            request("/a").withBody(jsonSchema(neverMatches).withOptional(true)),
            Not.not(request("/a").withBody(jsonSchema(neverMatches)))
        };
        for (HttpRequest matcher : matchers) {
            ExpectationSchemaCheck.check(capturingLogger(), new Expectation(matcher).withId("optional"));
        }
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(requestAnyOf(request("/a"), request("/b").withMethod(schemaString(neverMatches)))).withId("anyOf"));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(requestIf(request("/a").withHeader(schemaHeader("x-id", neverMatches)), request("/a"), request("/b").withBody(jsonSchema(neverMatches)))).withId("conditional"));

        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.anyOf[1].method schema $.type: \"integr\" is not a JSON Schema type, use one of array, boolean, integer, null, number, object, string (not refused, because a request can match without passing this schema)")));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.else.body JSON schema $.type: \"integr\"")));
        assertThat(messages(Level.WARN).size(), is(matchers.length + 2));
    }

    @Test
    public void shouldRefuseASchemaThatDoesNotCompileWhereverItIs() {
        RequestDefinition[] matchers = {
            requestAnyOf(request("/a"), request("/b").withHeader(schemaHeader("X-Count", BAD_PATTERN))),
            requestIf(request("/a"), request("/a"), request("/b").withHeader(schemaHeader("X-Count", BAD_PATTERN))),
            request("/a").withHeader(Header.header(string("X-Count"), notSchema(BAD_PATTERN))),
            request("/a").withHeader(Header.header(optional("X-Count"), schemaString(BAD_PATTERN))),
            request("/a").withBody(jsonSchema(BAD_PATTERN).withOptional(true))
        };
        for (RequestDefinition matcher : matchers) {
            assertThat(matcher.toString(), assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
                () -> ExpectationSchemaCheck.check(null, new Expectation(matcher).withId("bad"))).getMessage(),
                containsString("\"([a-z\" is not a valid regular expression"));
        }
    }

    @Test
    public void shouldRefuseASchemaThatCannotMatchInAnAllOfBodyOrTheOnlyAnyOfBranch() {
        assertThat(assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
                () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withBody(AllOfBody.allOf(jsonSchema("{\"type\": \"object\"}"), jsonSchema(BAD_TYPE)))).withId("allOf"))).getMessage(),
            containsString(" - httpRequest.body.allOf[1] JSON schema $.type: \"objct\" is not a JSON Schema type"));
        assertThat(assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
                () -> ExpectationSchemaCheck.check(null, new Expectation(requestAnyOf(request("/b").withBody(jsonSchema(BAD_TYPE)))).withId("anyOf"))).getMessage(),
            containsString(" - httpRequest.anyOf[0].body JSON schema $.type: \"objct\" is not a JSON Schema type"));
    }

    @Test
    public void shouldRefuseASchemaThatIsNotAJsonObjectWhereItsConstructorCompiledIt() {
        // notSchema, schemaString(schema, not) and JSON compile the schema, with a leading '!' when negated, so these threw before
        for (NottableSchemaString negated : new NottableSchemaString[]{notSchema("[1, 2]"), notSchema("true"), notSchema("5"), schemaString("[1, 2]", true)}) {
            String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
                () -> ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeader(Header.header(optional("x-id"), negated))).withId("bad"))).getMessage();

            assertThat(negated.toString(), message, containsString(" schema $: the schema cannot be compiled: a negated schema must be a JSON object"));
        }
        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeader(Header.header(optional("x-id"), schemaString("[1, 2]", false)))).withId("bad"))).getMessage();
        assertThat(message, containsString(" schema $: the schema cannot be compiled: it is not a JSON object"));
        assertThat(messages(Level.WARN), is(empty()));
    }

    @Test
    public void shouldRefuseASchemaNegatedWithALeadingNotThatIsNotAJsonObjectOnlyWhereItMustPass() {
        // schemaString("!...") does not compile a schema that is not a JSON object, so it was built and matches no value
        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeader(Header.header(string("x-id"), schemaString("![1, 2]")))).withId("bad"))).getMessage();
        assertThat(message, containsString(" - httpRequest.headers[\"x-id\"] schema $: is negated and not a JSON object, so it matches no value"));

        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeader(Header.header(optional("x-id"), schemaString("![1, 2]")))).withId("optional"));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(Not.not(request("/a").withHeader(Header.header(string("x-id"), schemaString("!5"))))).withId("negatedRequest"));

        assertThat(messages(Level.WARN), hasItem(allOf(containsString("optional"), containsString(" schema $: is negated and not a JSON object, so it matches no value (not refused, because a request can match without passing this schema)"))));
        assertThat(messages(Level.WARN), hasItem(allOf(containsString("negatedRequest"), containsString("httpRequest.headers[\"x-id\"] schema $: is negated and not a JSON object, so it matches no value"))));
    }

    @Test
    public void shouldSaveASchemaThatIsNotAJsonObjectAndWarnThatItMatchesEveryValue() {
        RequestMatchers requestMatchers = requestMatchers();

        requestMatchers.add(expectation("true", request("/a").withHeader(Header.header(string("x-id"), schemaString("true")))), Cause.API);

        assertThat(activeIds(requestMatchers), contains("true"));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.headers[\"x-id\"] schema $: is not a JSON object, so it is not used and matches every value")));
    }

    @Test
    public void shouldSayASchemaThatDoesNotCompileIsCheckedForOtherProblemsOnceItCompiles() {
        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withHeader(schemaHeader("X-Count", "{\"allOf\": [{\"type\": \"integr\"}], \"pattern\": \"([a\"}"))).withId("bad"))).getMessage();

        assertThat(message, startsWith("invalid schema in expectation bad, so it was not saved: 1 error:\n - httpRequest.headers[\"X-Count\"] schema $.pattern: "));
        assertThat(message, endsWith("\na schema that does not compile is checked for other problems once it compiles"));
    }

    @Test
    public void shouldOnlyWarnAboutASchemaUnderAMatchingKeyRegexKeyThatSelectsAnotherKeysValues() throws Exception {
        String dangling = "{\"$ref\": \"#/definitions/missing\"}";
        HttpRequest header = request("/a").withHeaders(new Headers(Header.header(string("x-.*"), schemaString(dangling)), Header.header("x-id", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY));
        HttpRequest query = request("/a").withQueryStringParameters(new Parameters(Parameter.param(string("q.*"), schemaString(dangling)), Parameter.param("q", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(header).withId("header"));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(query).withId("query"));

        // read from JSON, as a PUT reads it
        HttpState httpState = httpState(configuration());
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        httpState.handle(putExpectation(new org.mockserver.serialization.ExpectationSerializer(new MockServerLogger()).serialize(expectation("json", header))), responseWriter, false);

        assertThat(responseWriter.response.getStatusCode(), is(201));
        assertThat(httpState.firstMatchingExpectation(request("/a").withMethod("GET").withHeader("x-id", "abc")), notNullValue());
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.headers[\"x-.*\"] schema $.$ref: \"#/definitions/missing\" does not resolve to anything in the schema, so matching is undecided for every request (not refused, because a request can match without passing this schema)")));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.queryStringParameters[\"q.*\"] schema $.$ref")));
    }

    @Test(timeout = 3_000)
    public void shouldNotRunAMatchingKeyRegexKeyWhenTheExpectationIsSaved() {
        // matching a catastrophic regex key against the other key takes the regex timeout, 5 s, so saving must not do it
        String neverMatches = "{\"type\": \"integr\"}";
        Headers headers = new Headers(Header.header(string("((x+)+)\\2y0"), schemaString(neverMatches)), Header.header(string("x".repeat(31)), schemaString(neverMatches)))
            .withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY);

        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeaders(headers)).withId("regexKey"))).getMessage();

        // the literal key selects only itself, so its schema must pass; the regex key may select the other's values
        assertThat(message, containsString(" - httpRequest.headers[\"" + "x".repeat(31) + "\"] schema $.type: \"integr\""));
        assertThat(message, not(containsString("httpRequest.headers[\"((x+)+)")));
    }

    @Test
    public void shouldOnlyWarnAboutAMatchingKeySchemaBesideANegatedKeyWithValues() {
        // a negated key matches every key it does not name, so its values are pooled with the literal key's
        String neverMatches = "{\"type\": \"integr\"}";
        HttpRequest header = request().withHeaders(new Headers(Header.header(string("x-id"), schemaString(neverMatches)), Header.header(NottableString.not("y"), string("abc"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY));
        HttpRequest query = request().withQueryStringParameters(new Parameters(Parameter.param(string("q"), schemaString(neverMatches)), Parameter.param(NottableString.not("z"), string("abc"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY));

        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(header).withId("negatedHeader"));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(query).withId("negatedQuery"));

        assertThat(matches(header, request("/a").withMethod("GET").withHeader("x-id", "abc")), is(true));
        assertThat(matches(query, request("/a").withMethod("GET").withQueryStringParameter("q", "abc")), is(true));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.headers[\"x-id\"] schema $.type: \"integr\" is not a JSON Schema type")));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.queryStringParameters[\"q\"] schema $.type: \"integr\" is not a JSON Schema type")));
    }

    @Test
    public void shouldOnlyWarnAboutAMatchingKeySchemaUnderANumericComparisonOrAcceptKey() {
        // "> 5" and "accept:text/plain" are not literal keys: each selects the values of the other key too
        String neverMatches = "{\"type\": \"integr\"}";
        HttpRequest numeric = request().withHeaders(new Headers(Header.header(string("> 5"), schemaString(neverMatches)), Header.header("6", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY));
        HttpRequest accept = request().withHeaders(new Headers(Header.header(string("accept:text/plain"), schemaString(neverMatches)), Header.header("text/plain", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY));

        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(numeric).withId("numericKey"));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(accept).withId("acceptKey"));

        assertThat(matches(numeric, request("/a").withMethod("GET").withHeader("6", "abc")), is(true));
        assertThat(matches(accept, request("/a").withMethod("GET").withHeader("text/plain", "abc")), is(true));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.headers[\"> 5\"] schema $.type: \"integr\"")));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.headers[\"accept:text/plain\"] schema $.type: \"integr\"")));
    }

    @Test
    public void shouldCountEveryProblemAndListTheFirstTwenty() {
        List<Header> headers = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            headers.add(Header.header(string("x-" + i), schemaString("{\"type\": \"integr\"}")));
        }

        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withHeaders(headers)).withId("many"))).getMessage();

        assertThat(message, containsString("so it was not saved: 21 errors:\n"));
        assertThat(message.split("\n - httpRequest.headers", -1).length - 1, is(20));
        assertThat(message, endsWith("\n - and 1 more"));
    }

    @Test
    public void shouldCountEveryProblemOfOneSchemaWithMoreThanTwenty() {
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < 25; i++) {
            properties.append(i > 0 ? ", " : "").append("\"p").append(i).append("\": {\"type\": \"string\", \"pattern\": \"([a-z\"}");
        }

        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withBody(jsonSchema("{\"properties\": {" + properties + "}}"))).withId("one"))).getMessage();

        assertThat(message, containsString("so it was not saved: 25 errors:\n"));
        assertThat(message.split("\n - httpRequest.body", -1).length - 1, is(20));
        assertThat(message, containsString("\n - and 5 more\n"));
    }

    @Test
    public void shouldCountTheUnlistedWarningsOfOneSchemaThatNeedNotPass() {
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < 25; i++) {
            properties.append(i > 0 ? ", " : "").append("\"p").append(i).append("\": {\"type\": \"strng\"}");
        }

        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeader(Header.header(optional("x-id"), schemaString("{\"properties\": {" + properties + "}}")))).withId("optional"));

        assertThat(messages(Level.WARN), hasItem(containsString(" - and 5 more")));
    }

    @Test
    public void shouldEscapeControlCharactersInTheMessageAndTheLog() {
        String forgedName = "x-id\r\n - httpRequest.body forged\u001b[31m";
        String forgedType = "{\"type\": \"integr\\n - forged\\u001b[31m\"}";
        String forgedXsd = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">\n"
            + "  <xs:element name=\"id\" type=\"xs:no&#10; - forged&#13;\"/>\n"
            + "</xs:schema>";
        List<String> messages = new ArrayList<>();
        for (HttpRequest request : List.of(
            request("/a").withHeader(Header.header(string(forgedName), schemaString("{\"type\": \"integr\"}"))),
            request("/a").withHeader(Header.header(string("x-id"), schemaString(forgedType))),
            request("/a").withBody(jsonSchema(forgedType)),
            request("/a").withBody(xmlSchema(forgedXsd)))) {
            messages.add(assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
                () -> ExpectationSchemaCheck.check(null, new Expectation(request).withId("forged"))).getMessage());
        }
        String forgedId = "id\r\n - httpRequest.body forged\u001b[31m";
        messages.add(assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withBody(jsonSchema("{\"type\": \"integr\"}"))).withId(forgedId))).getMessage());
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeader(Header.header(optional(forgedName), schemaString(forgedType)))).withId("forgedWarning"));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request("/a").withHeader(Header.header(optional("x-id"), schemaString("{\"type\": \"integr\"}")))).withId(forgedId));
        requestMatchers().update(new Expectation[]{expectation(forgedId, request("/a").withBody(jsonSchema("{\"type\": \"integr\"}")))}, new Cause("initializer.json", Cause.Type.FILE_INITIALISER));
        messages.addAll(messages(Level.WARN));
        messages.addAll(messages(Level.ERROR));

        assertThat(messages.size(), is(8));
        for (String message : messages) {
            assertThat(message, not(containsString("\u001b")));
            assertThat(message, not(containsString("\r")));
            for (String line : message.split("\n")) {
                // a forged line would start where the caller's text did
                assertThat(line.trim(), not(startsWith("- httpRequest.body forged")));
                assertThat(line.trim(), not(startsWith("- forged")));
            }
        }
        assertThat(messages.get(0), containsString("x-id\\r\\n - httpRequest.body forged"));
        assertThat(messages.get(1), containsString("\"integr\\n - forged"));
        assertThat(messages.get(4), startsWith("invalid schema in expectation id\\r\\n - httpRequest.body forged"));
        assertThat(messages.get(4), containsString("[31m, so it was not saved: 1 error:"));
    }

    @Test
    public void shouldOnlyWarnAboutAPathSchemaMatchedAsATemplateBecauseOfPathParameters() {
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request().withPath(schemaString("{\"type\": \"integr\"}")).withPathParameter(Parameter.param(optional("id"), string("1")))).withId("template"));

        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.path schema $.type: \"integr\" is not a JSON Schema type, use one of array, boolean, integer, null, number, object, string (not refused, because a request can match without passing this schema)")));
    }

    @Test
    public void shouldWarnThatPathParametersAreNotMatchedWithoutAPath() {
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request().withPathParameter(string("id"), schemaString("{\"type\": \"integr\"}"))).withId("noPath"));
        ExpectationSchemaCheck.check(capturingLogger(), new Expectation(request().withPathParameter(string("id"), string("1"))).withId("noSchema"));

        assertThat(messages(Level.WARN).size(), is(1));
        assertThat(messages(Level.WARN).get(0), allOf(
            containsString("noPath"),
            containsString("httpRequest.pathParameters are not matched, because path parameters are only matched when the expectation has a path")
        ));
    }

    @Test
    public void shouldNotEchoTheUserInfoOrQueryOfAnXmlSchemaReference() {
        String secret = "s3cretPassw0rd";
        for (String namespace : new String[]{"https://user:" + secret + "@192.0.2.1/ns?token=" + secret, "ns/x.xsd?token=" + secret}) {
            String xsd = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" xmlns:other=\"" + namespace + "\">\n"
                + "  <xs:element name=\"id\" type=\"other:missing\"/>\n"
                + "</xs:schema>";

            String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
                () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withBody(xmlSchema(xsd))).withId("xsd"))).getMessage();

            assertThat(message, containsString(namespace.startsWith("https") ? "in the namespace https://192.0.2.1/ns " : "in the namespace ns/x.xsd "));
            assertThat(message, not(containsString(secret)));
        }
    }

    @Test
    public void shouldRemoveAQueryWithAnAssignmentExactlyAsTheRegularExpressionDoes() {
        java.util.Random random = new java.util.Random(11);
        String alphabet = "ab1:/@?#=.- '\"\t";
        for (int i = 0; i < 20_000; i++) {
            StringBuilder text = new StringBuilder();
            for (int length = random.nextInt(24); length > 0; length--) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String expected = text.toString().replaceAll("([^\\s'\"?#]+)\\?[^\\s'\"#]*=[^\\s'\"#]*", "$1");
            assertThat(text.toString(), ExpectationSchemaCheck.withoutQueries(text.toString()), is(expected));
        }
    }

    @Test(timeout = 20_000)
    public void shouldCheckASchemaWithAVeryLongReferenceInLinearTime() {
        String longName = "a".repeat(1_000_000);
        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withBody(jsonSchema("{\"$ref\": \"#/definitions/" + longName + "\"}"))).withId("long"))).getMessage();
        assertThat(message.length(), lessThan(1_000));

        String xsd = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" xmlns:other=\"" + longName + "?q=" + longName + "\">\n"
            + "  <xs:element name=\"id\" type=\"other:missing\"/>\n"
            + "</xs:schema>";
        message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withBody(xmlSchema(xsd))).withId("xsd"))).getMessage();
        assertThat(message.length(), lessThan(1_000));
        assertThat(ExpectationSchemaCheck.withoutQueries(longName + "?" + longName).length(), is(longName.length() * 2 + 1));
    }

    @Test
    public void shouldCutALongXmlSchemaProblem() {
        // the parser refuses a value over 1,000 characters, so a long namespace is under that
        String namespace = "urn:" + "a".repeat(900);
        String xsd = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" xmlns:other=\"" + namespace + "\">\n"
            + "  <xs:element name=\"id\" type=\"other:missing\"/>\n"
            + "</xs:schema>";

        String message = assertThrows(ExpectationSchemaCheck.InvalidSchemaException.class,
            () -> ExpectationSchemaCheck.check(null, new Expectation(request("/a").withBody(xmlSchema(xsd))).withId("xsd"))).getMessage();

        assertThat(message, containsString("in the namespace urn:aaa"));
        assertThat(message, containsString("..."));
        assertThat(message.length(), lessThan(700));
    }

    @Test
    public void shouldSaveValidSchemas() {
        RequestMatchers requestMatchers = requestMatchers();

        requestMatchers.add(expectation("json", request("/a").withBody(jsonSchema("{\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"integer\"}}}"))), Cause.API);
        requestMatchers.add(expectation("header", request("/a").withHeader(schemaHeader("X-Count", "{\"type\": \"integer\", \"minimum\": 1}"))), Cause.API);
        requestMatchers.add(expectation("xsd", request("/a").withBody(xmlSchema(VALID_XSD))), Cause.API);

        assertThat(activeIds(requestMatchers), containsInAnyOrder("json", "header", "xsd"));
        assertThat(messages(Level.WARN), is(empty()));
    }

    @Test
    public void shouldSaveASchemaWithAnUnknownKeywordAndWarn() {
        RequestMatchers requestMatchers = requestMatchers();

        requestMatchers.add(expectation("typo", request("/a").withBody(jsonSchema("{\"type\": \"object\", \"requird\": [\"id\"]}"))), Cause.API);

        assertThat(activeIds(requestMatchers), contains("typo"));
        assertThat(messages(Level.WARN), hasItem(allOf(
            containsString("typo"),
            containsString("httpRequest.body JSON schema $.requird: unknown keyword \"requird\", which is ignored (did you mean \"required\"?)")
        )));
    }

    @Test
    public void shouldSaveASchemaThatOnlyBreaksTheSpecificationOrSomeRequestsAndWarn() {
        RequestMatchers requestMatchers = requestMatchers();

        requestMatchers.add(expectation("minLength", request("/a").withBody(jsonSchema("{\"type\": \"string\", \"minLength\": \"3\"}"))), Cause.API);
        requestMatchers.add(expectation("optional", request("/a").withBody(jsonSchema("{\"type\": \"object\", \"properties\": {\"id\": {\"$ref\": \"#/definitions/missing\"}}}"))), Cause.API);

        assertThat(activeIds(requestMatchers), containsInAnyOrder("minLength", "optional"));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.body JSON schema $.minLength: string found, integer expected; this is not valid JSON Schema, so it may not match the way it reads")));
        assertThat(messages(Level.WARN), hasItem(containsString("httpRequest.body JSON schema $.properties.id.$ref: \"#/definitions/missing\" does not resolve to anything in the schema, so matching is undecided for a request that reaches it")));
    }

    @Test
    public void shouldSaveASchemaOfAnUnsupportedDraftAndWarn() {
        RequestMatchers requestMatchers = requestMatchers();

        requestMatchers.add(expectation("draft3", request("/a").withBody(jsonSchema("{\"$schema\": \"http://json-schema.org/draft-03/schema#\", \"type\": \"string\"}"))), Cause.API);

        assertThat(activeIds(requestMatchers), contains("draft3"));
        assertThat(messages(Level.WARN), hasItem(containsString("is not a JSON Schema draft MockServer supports")));
    }

    @Test
    public void shouldSkipOnlyTheInvalidExpectationOfALoadWithAnError() {
        RequestMatchers requestMatchers = requestMatchers();
        Expectation bad = expectation("bad", request("/bad").withBody(jsonSchema(BAD_PATTERN)));

        List<Expectation> skipped = requestMatchers.update(new Expectation[]{
            expectation("one", request("/one")),
            bad,
            expectation("two", request("/two"))
        }, new Cause("initializer.json", Cause.Type.FILE_INITIALISER));

        assertThat(skipped, contains(bad));
        assertThat(activeIds(requestMatchers), contains("one", "two"));
        assertThat(messages(Level.ERROR), hasItem(allOf(
            containsString("skipped expectation"),
            containsString("bad"),
            containsString("initializer.json"),
            containsString("httpRequest.body JSON schema $.pattern: \"([a-z\" is not a valid regular expression")
        )));
        assertThat(requestMatchers.takeSkippedUnbuildableExpectations("initializer.json"), is(true));
    }

    @Test
    public void shouldRefuseAPutWithAnInvalidSchemaWithoutSavingAnyOfItsExpectations() {
        HttpState httpState = httpState(configuration());
        String json = "[" +
            "{\"id\": \"good\", \"httpRequest\": {\"path\": \"/good\"}, \"httpResponse\": {\"statusCode\": 200}}," +
            "{\"id\": \"bad\", \"httpRequest\": {\"path\": \"/bad\", \"body\": {\"type\": \"JSON_SCHEMA\", \"jsonSchema\": {\"type\": \"objectt\"}}}, \"httpResponse\": {\"statusCode\": 200}}" +
            "]";

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> httpState.handle(putExpectation(json), new CapturingResponseWriter(), false));

        assertThat(refused.getMessage(), is("invalid schema in expectation bad, so none of the 2 expectations in this request was saved: 1 error:\n"
            + " - httpRequest.body JSON schema $.type: \"objectt\" is not a JSON Schema type, use one of array, boolean, integer, null, number, object, string"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void shouldRefuseAPutWithAnInvalidHeaderSchema() {
        HttpState httpState = httpState(configuration());
        String json = "{\"id\": \"bad\", \"httpRequest\": {\"path\": \"/bad\", \"headers\": {\"X-Id\": [{\"schema\": {\"$ref\": \"#/definitions/id\"}}]}, \"cookies\": {\"session\": {\"schema\": {\"type\": \"string\", \"$ref\": \"#/definitions/session\"}}}}, \"httpResponse\": {\"statusCode\": 200}}";

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> httpState.handle(putExpectation(json), new CapturingResponseWriter(), false));

        assertThat(refused.getMessage(), is("invalid schema in expectation bad, so it was not saved: 2 errors:\n"
            + " - httpRequest.headers[\"X-Id\"] schema $.$ref: \"#/definitions/id\" does not resolve to anything in the schema, so matching is undecided for every request\n"
            + " - httpRequest.cookies[\"session\"] schema $.$ref: \"#/definitions/session\" does not resolve to anything in the schema, so matching is undecided for every request"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void shouldSaveAPutWithValidSchemas() {
        HttpState httpState = httpState(configuration());
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        String json = "{\"id\": \"good\", \"httpRequest\": {\"path\": \"/good\", \"headers\": {\"X-Count\": [{\"schema\": {\"type\": \"integer\"}}]}, \"body\": {\"type\": \"JSON_SCHEMA\", \"jsonSchema\": {\"type\": \"object\"}}}, \"httpResponse\": {\"statusCode\": 200}}";

        httpState.handle(putExpectation(json), responseWriter, false);

        assertThat(responseWriter.response.getStatusCode(), is(201));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(1));
    }

    @Test
    public void shouldLoadAnInitialisationFileSkippingOnlyTheExpectationWithAnInvalidSchema() throws Exception {
        File initializationFile = temporaryFolder.newFile("initializer.json");
        Files.write(initializationFile.toPath(), ("[" +
            "{\"id\": \"good\", \"httpRequest\": {\"path\": \"/good\"}, \"httpResponse\": {\"statusCode\": 200}}," +
            "{\"id\": \"bad\", \"httpRequest\": {\"path\": \"/bad\", \"body\": {\"type\": \"JSON_SCHEMA\", \"jsonSchema\": {\"type\": \"string\", \"$ref\": \"#/definitions/missing\"}}}, \"httpResponse\": {\"statusCode\": 200}}" +
            "]").getBytes(StandardCharsets.UTF_8));

        HttpState httpState = httpState(configuration().initializationJsonPath(initializationFile.getAbsolutePath()));

        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).stream().map(Expectation::getId).collect(Collectors.toList()), contains("good"));
        assertThat(messages(Level.ERROR), hasItem(allOf(
            containsString("skipped expectation"),
            containsString("bad"),
            containsString("httpRequest.body JSON schema $.$ref: \"#/definitions/missing\" does not resolve to anything in the schema")
        )));
    }
}
