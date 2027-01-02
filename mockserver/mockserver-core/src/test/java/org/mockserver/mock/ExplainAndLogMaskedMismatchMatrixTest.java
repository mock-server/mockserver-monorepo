package org.mockserver.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockito.ArgumentCaptor;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.MediaType;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.RequestDefinitionSerializer;
import org.mockserver.verify.Verification;
import org.mockserver.verify.VerificationTimes;
import org.slf4j.Logger;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_NOT_MATCHED;
import static org.mockserver.log.model.LogEntry.LogMessageType.NO_MATCH_RESPONSE;
import static org.mockserver.matchers.MatchType.ONLY_MATCHING_FIELDS;
import static org.mockserver.matchers.MatchType.STRICT;
import static org.mockserver.model.Cookie.cookie;
import static org.mockserver.model.Cookie.schemaCookie;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.Header.schemaHeader;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.JsonPathBody.jsonPath;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.Parameter.schemaParam;
import static org.mockserver.model.ParameterBody.params;
import static org.mockserver.model.RegexBody.regex;
import static org.mockserver.model.StringBody.subString;
import static org.mockserver.model.XPathBody.xpath;
import static org.mockserver.model.XmlBody.xml;
import static org.mockserver.model.XmlSchemaBody.xmlSchema;

/**
 * Every matcher kind, in every output that explains a mismatch from the event log's side: explain, explainUnmatched,
 * debugMismatch, and the did-not-match entry as the log is retrieved in each format and as it is written to stdout.
 * With {@code redactSecretsInLog} on, no output shows a credential field's value, its length or its item count, and
 * each schema problem is still the real match's; with it off, the values are shown as before.
 */
@RunWith(Parameterized.class)
public class ExplainAndLogMaskedMismatchMatrixTest {

    private static final String SECRET = "s3cr3t-value";
    private static final String EXPECTED_SECRET = "expected-pw-42";
    private static final String CORRELATION_ID = "masked-mismatch";
    private static final String IN_EXPLANATIONS = "explanations only:";
    private static final List<String> EXPLANATIONS = java.util.Arrays.asList("explain", "explainUnmatched", "debugMismatch", "because", "404 diagnostic");
    // the outputs that mask credentials whatever redactSecretsInLog says
    private static final List<String> ALWAYS_MASKED = java.util.Arrays.asList("404 diagnostic", "verify 406");
    private static final String FORM = MediaType.APPLICATION_FORM_URLENCODED.toString();
    private static final String XML_SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"login\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"password\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:minLength value=\"40\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"name\" type=\"xs:string\"/></xs:sequence></xs:complexType></xs:element></xs:schema>";
    private static final String XML_RECEIVED = "<login><password>" + SECRET + "</password><name>alice</name></login>";
    private static final String JSON_RECEIVED = "{\"password\":\"" + SECRET + "\",\"name\":\"alice\"}";

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private final String name;
    private final String bodyFields;
    private final HttpRequest expected;
    private final HttpRequest received;
    private final String[] hidden;
    private final boolean redactSecretsInLog;
    private HttpState httpState;

    @Parameterized.Parameters(name = "{0}, redactSecretsInLog: {5}")
    public static Collection<Object[]> cases() {
        List<Object[]> cases = new ArrayList<>();
        for (boolean redact : new boolean[]{false, true}) {
            // JSON bodies
            cases.add(row("json only matching fields", "password", request().withBody(json("{\"password\":\"" + EXPECTED_SECRET + "\"}", ONLY_MATCHING_FIELDS)), jsonRequest(), redact, SECRET, EXPECTED_SECRET));
            cases.add(row("json strict", "password", request().withBody(json("{\"password\":\"" + EXPECTED_SECRET + "\",\"name\":\"alice\"}", STRICT)), jsonRequest(), redact, SECRET, EXPECTED_SECRET));
            cases.add(row("json schema minLength", "password", request().withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\",\"minLength\":40}}}")), jsonRequest(), redact, SECRET, "found 12", "12 characters"));
            cases.add(row("json schema minItems", "password", request().withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"array\",\"minItems\":5}}}")),
                request("/login").withMethod("POST").withBody(json("{\"password\":[\"" + SECRET + "\",\"" + SECRET + "-b\",\"" + SECRET + "-c\"],\"name\":\"alice\"}")), redact, SECRET, "found 3", "3 items"));
            // the log writes an expectation as authored, so only the explanations hide a value its regex, JSON path or XPath names
            cases.add(row("json path", "password", request().withBody(jsonPath("$[?(@.password == '" + EXPECTED_SECRET + "')]")), jsonRequest(), redact, SECRET, IN_EXPLANATIONS + EXPECTED_SECRET));
            cases.add(row("regex", "password", request().withBody(regex("^\\{\"password\":\"" + EXPECTED_SECRET + "\".*")), jsonRequest(), redact, SECRET, IN_EXPLANATIONS + EXPECTED_SECRET));
            cases.add(row("substring", "password", request().withBody(subString("\"password\":\"" + EXPECTED_SECRET + "\"")), jsonRequest(), redact, SECRET, EXPECTED_SECRET));
            // XML bodies
            cases.add(row("xml", "password", request().withBody(xml("<login><password>" + EXPECTED_SECRET + "</password><name>bob</name></login>")), xmlRequest(), redact, SECRET, EXPECTED_SECRET));
            cases.add(row("xpath", "password", request().withBody(xpath("/login[password='" + EXPECTED_SECRET + "']")), xmlRequest(), redact, SECRET, IN_EXPLANATIONS + EXPECTED_SECRET));
            cases.add(row("xml schema", "password", request().withBody(xmlSchema(XML_SCHEMA)), xmlRequest(), redact, SECRET, "found 12", "length = '12'"));
            // form bodies
            cases.add(row("form parameters", "password", request().withBody(params(param("password", "^[0-9]+$"))), formRequest(), redact, SECRET));
            cases.add(row("form parameters schema", "password", request().withBody(params(schemaParam("password", "{\"type\":\"string\",\"minLength\":40}"))), formRequest(), redact, SECRET, "found 12", "12 characters"));
            cases.add(row("form json schema", "password", request().withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\",\"pattern\":\"^[0-9]+$\"}}}")), formRequest(), redact, SECRET));
            // a form credential however it is written, matched as text: as sent, decoded, + for a space, either hex case,
            // encoded twice, and under an encoded name
            for (String[] spelling : new String[][]{
                {"percent-encoded", "password", "s3cr3t-value%21"},
                {"plus for a space", "password", "s3cr3t+value"},
                {"lower-case hex", "password", "s3cr3t-value%2f"},
                {"encoded letters", "password", "%73%33cr3t-value"},
                {"encoded twice", "password", "s3cr3t-value%2521"},
                {"encoded name", "pass%77ord", "s3cr3t-value%21"},
                {"name encoded twice", "pass%2577ord", "s3cr3t-value%21"}}) {
                HttpRequest encodedForm = request("/login").withMethod("POST").withHeader("Content-Type", FORM).withBody(spelling[1] + "=" + spelling[2] + "&name=alice");
                cases.add(row("form string, " + spelling[0], "password", request().withBody("password=expected-pw%2142&name=bob"), encodedForm, redact,
                    spelling[2], "s3cr3t", "expected-pw", "expected-pw%2142"));
                cases.add(row("form regex, " + spelling[0], "password", request().withBody(regex("password=expected-pw%2142.*")), encodedForm, redact,
                    spelling[2], "s3cr3t", IN_EXPLANATIONS + "expected-pw"));
            }
            cases.add(row("query parameter, encoded", "", request().withQueryStringParameter(param("api_key", "expected-pw 42!")),
                request("/login").withMethod("POST").withQueryStringParameter(param("api_key", "s3cr3t value!/")), redact, "s3cr3t", "expected-pw"));
            // a logged request shows its path as received, as the log cannot tell which segment is a credential
            cases.add(rowAt("path parameter, encoded", "", "/login/{api_key}", request().withPathParameter(param("api_key", "expected-pw!42")),
                request("/login/s3cr3t-value%21").withMethod("POST"), redact, IN_EXPLANATIONS + "s3cr3t", IN_EXPLANATIONS + "expected-pw"));
            // credentials by name, masked as before whatever the setting
            cases.add(row("header", "", request().withHeader(schemaHeader("X-Api-Key", "{\"type\":\"string\",\"minLength\":40}")),
                request("/login").withMethod("POST").withHeader(header("X-Api-Key", SECRET)), redact, SECRET));
            cases.add(row("query parameter", "", request().withQueryStringParameter(schemaParam("api_key", "{\"type\":\"string\",\"pattern\":\"^[0-9]+$\"}")),
                request("/login").withMethod("POST").withQueryStringParameter(param("api_key", SECRET)), redact, SECRET));
            cases.add(row("cookie", "", request().withCookie(schemaCookie("session", "{\"type\":\"string\",\"pattern\":\"^[0-9]+$\"}")),
                request("/login").withMethod("POST").withCookie(cookie("session", SECRET)), redact, SECRET));
        }
        return cases;
    }

    private static Object[] row(String name, String bodyFields, HttpRequest expected, HttpRequest received, boolean redact, String... hidden) {
        return rowAt(name, bodyFields, "/login", expected, received, redact, hidden);
    }

    private static Object[] rowAt(String name, String bodyFields, String path, HttpRequest expected, HttpRequest received, boolean redact, String... hidden) {
        return new Object[]{name, bodyFields, expected.withPath(path).withMethod("POST"), received, hidden, redact};
    }

    private static HttpRequest jsonRequest() {
        return request("/login").withMethod("POST").withBody(json(JSON_RECEIVED));
    }

    private static HttpRequest xmlRequest() {
        return request("/login").withMethod("POST").withHeader("Content-Type", "application/xml").withBody(xml(XML_RECEIVED));
    }

    private static HttpRequest formRequest() {
        return request("/login").withMethod("POST").withHeader("Content-Type", FORM).withBody("password=" + SECRET + "&name=alice");
    }

    public ExplainAndLogMaskedMismatchMatrixTest(String name, String bodyFields, HttpRequest expected, HttpRequest received, String[] hidden, boolean redactSecretsInLog) {
        this.name = name;
        this.bodyFields = bodyFields;
        this.expected = expected;
        this.received = received;
        this.hidden = hidden;
        this.redactSecretsInLog = redactSecretsInLog;
    }

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test
    public void shouldShowNoMaskedValueLengthOrCountWhenRedactingAndTheValuesWhenNot() throws Exception {
        Map<String, String> outputs = outputs(redactSecretsInLog);
        for (Map.Entry<String, String> output : outputs.entrySet()) {
            assertThat(name + ": " + output.getKey() + " is empty", output.getValue().isEmpty(), is(false));
        }
        for (Map.Entry<String, String> output : outputs.entrySet()) {
            if (redactSecretsInLog || ALWAYS_MASKED.contains(output.getKey())) {
                for (String value : hidden) {
                    if (value.startsWith(IN_EXPLANATIONS)) {
                        if (!EXPLANATIONS.contains(output.getKey())) {
                            continue;
                        }
                        value = value.substring(IN_EXPLANATIONS.length());
                    }
                    assertThat(name + ": " + output.getKey() + " shows " + value + ":\n" + output.getValue(), output.getValue(), not(containsString(value)));
                }
            }
        }
        if (redactSecretsInLog) {
            assertNoFixCopiesAHiddenValueOrAMask(outputs.get("explainUnmatched"));
        } else if (!bodyFields.isEmpty()) {
            assertThat(name + ": explainUnmatched hides the value with redactSecretsInLog off", outputs.get("explainUnmatched"), containsString(hidden[0]));
            assertThat(name + ": the log hides the value with redactSecretsInLog off", outputs.get("retrieve LOGS"), containsString(hidden[0]));
        }
    }

    // a suggested fix leaves out a patch that would copy a masked value, in any spelling or as raw bytes, or a mask
    private void assertNoFixCopiesAHiddenValueOrAMask(String explainUnmatched) throws Exception {
        List<String> fixes = new ArrayList<>();
        for (JsonNode fix : objectMapper.readTree(explainUnmatched).findValues("suggestedFix")) {
            fixes.add(fix.toString());
            for (JsonNode rawBytes : fix.findValues("rawBytes")) {
                fixes.add(new String(java.util.Base64.getDecoder().decode(rawBytes.asText()), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        for (String fix : fixes) {
            for (String value : hidden) {
                String shown = value.startsWith(IN_EXPLANATIONS) ? value.substring(IN_EXPLANATIONS.length()) : value;
                assertThat(name + ": a suggested fix copies " + shown + ":\n" + fix, fix, not(containsString(shown)));
            }
            assertThat(name + ": a suggested fix holds a mask:\n" + fix, fix, not(containsString("***REDACTED***")));
            assertThat(name + ": a suggested fix holds a mask:\n" + fix, fix, not(containsString("(value masked)")));
        }
    }

    @Test
    public void shouldSayWhatDifferedInAMaskedXmlBody() throws Exception {
        Assume.assumeTrue(name.equals("xml") && redactSecretsInLog);
        Map<String, String> outputs = outputs(true);

        for (String output : new String[]{"explain", "because"}) {
            assertThat(output, outputs.get(output), containsString("Expected text value (value masked) but was (value masked) - comparing <password ...>***REDACTED***</password> at /login[1]/password[1]/text()[1]"));
            assertThat(output, outputs.get(output), containsString("<password>***REDACTED***</password><name>bob</name>"));
        }
    }

    @Test
    public void shouldGiveTheSameSchemaProblemsWithAndWithoutMasking() throws Exception {
        List<String> shown = problems(outputs(redactSecretsInLog));
        stopHttpState();
        List<String> real = problems(outputs(false));

        assertThat(name, shown, is(real));
    }

    private Map<String, String> outputs(boolean redact) throws Exception {
        Configuration configuration = configuration().logLevel(Level.INFO).redactSecretsInLog(redact).fixtureBodyRedactFields(bodyFields);
        MockServerLogger logger = new MockServerLogger(configuration, ExplainAndLogMaskedMismatchMatrixTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        httpState.add(new Expectation(expected.clone()).withId("login").thenRespond(response()));
        HttpRequest arrived = (HttpRequest) received.clone().withLogCorrelationId(CORRELATION_ID);
        assertThat(name + ": the expectation matches", httpState.firstMatchingExpectation(arrived) == null, is(true));
        httpState.log(new LogEntry().setType(NO_MATCH_RESPONSE).setLogLevel(Level.INFO).setCorrelationId(CORRELATION_ID)
            .setHttpRequest(arrived).setHttpResponse(response().withStatusCode(404))
            .setMessageFormat("no expectation for:{}returning response:{}").setArguments(arrived, response().withStatusCode(404)));

        Map<String, String> outputs = new LinkedHashMap<>();
        outputs.put("explain", awaited(() -> httpState.explain(request("/mockserver/explain").withMethod("PUT").withQueryStringParameter("correlationId", CORRELATION_ID)).getBodyAsString(), "closest"));
        outputs.put("explainUnmatched", awaited(() -> httpState.explainUnmatched(request().withMethod("PUT").withBody("{\"limit\":10,\"suggestFixes\":true}")).getBodyAsString(), "login"));
        outputs.put("debugMismatch", httpState.debugMismatch(request().withMethod("PUT").withBody(new RequestDefinitionSerializer(new MockServerLogger()).serialize(received))).getBodyAsString());
        for (String format : new String[]{null, "JSON", "LOG_ENTRIES"}) {
            HttpRequest retrieve = request("/mockserver/retrieve").withMethod("PUT").withQueryStringParameter("type", "LOGS");
            if (format != null) {
                retrieve.withQueryStringParameter("format", format);
            }
            String logs = awaited(() -> httpState.retrieve(retrieve).getBodyAsString(), "didn't match");
            outputs.put("retrieve LOGS" + (format == null ? "" : " " + format), "LOG_ENTRIES".equals(format) ? withoutStoredExpectations(logs) : logs);
        }
        RequestMatchers.ClosestMatchHint closest = httpState.findClosestMatchHint(arrived, true);
        RequestMatchers.ClosestMatchHint diagnostic = closest == null ? null : httpState.getRequestMatchers().masked(arrived, closest);
        outputs.put("404 diagnostic", diagnostic == null ? "no closest match" : diagnostic.getDifferences() + " " + objectMapper.writeValueAsString(diagnostic.getSchemaProblems()));
        outputs.put("verify 406", httpState.verify(new Verification().withRequest(expected.clone()).withTimes(VerificationTimes.atLeast(1))).get(10, SECONDS));
        LogEntry notMatched = notMatchedEntry();
        outputs.put("because", notMatched.getBecause());
        outputs.put("stdout", stdout(notMatched, configuration().logLevel("INFO").redactSecretsInLog(redact).fixtureBodyRedactFields(bodyFields).compactLogFormat(false)));
        outputs.put("stdout compact", stdout(notMatched, configuration().logLevel("INFO").redactSecretsInLog(redact).fixtureBodyRedactFields(bodyFields).compactLogFormat(true)));
        return outputs;
    }

    // LOG_ENTRIES writes an entry's stored expectation as its author wrote it, whatever redactSecretsInLog says
    private String withoutStoredExpectations(String logEntries) throws Exception {
        JsonNode entries = objectMapper.readTree(logEntries);
        for (JsonNode entry : entries) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) entry).remove("expectation");
        }
        return objectMapper.writeValueAsString(entries);
    }

    private LogEntry notMatchedEntry() throws Exception {
        CompletableFuture<List<LogEntry>> entries = new CompletableFuture<>();
        httpState.getMockServerLog().retrieveLogEntriesByCorrelationId(CORRELATION_ID, entries::complete);
        for (LogEntry entry : entries.get(10, SECONDS)) {
            if (entry.getType() == EXPECTATION_NOT_MATCHED && entry.getBecause() != null) {
                return entry;
            }
        }
        throw new AssertionError(name + ": no did-not-match entry was logged");
    }

    private static String stdout(LogEntry entry, Configuration configuration) {
        Logger logger = mock(Logger.class);
        when(logger.isInfoEnabled()).thenReturn(true);
        MockServerLogger.writeToSystemOut(logger, entry, configuration);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(logger).info(message.capture(), nullable(Throwable.class));
        return message.getValue();
    }

    private interface Output {
        String get() throws Exception;
    }

    private static String awaited(Output output, String expectedText) throws Exception {
        String value = output.get();
        for (long deadline = System.currentTimeMillis() + 10_000; !value.contains(expectedText) && System.currentTimeMillis() < deadline; value = output.get()) {
            Thread.sleep(20);
        }
        return value;
    }

    // kind, keyword, pointer and location of every schema problem each JSON output gives, in order
    private List<String> problems(Map<String, String> outputs) throws Exception {
        List<String> described = new ArrayList<>();
        for (String output : new String[]{"explain", "explainUnmatched", "debugMismatch"}) {
            collect(output, objectMapper.readTree(outputs.get(output)), described);
        }
        return described;
    }

    private static void collect(String output, JsonNode node, List<String> described) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (field.getKey().equals("schemaProblems")) {
                    Iterator<Map.Entry<String, JsonNode>> byField = field.getValue().fields();
                    while (byField.hasNext()) {
                        Map.Entry<String, JsonNode> problems = byField.next();
                        for (JsonNode problem : problems.getValue()) {
                            described.add(output + " " + problems.getKey() + " " + problem.path("kind").asText() + " " + problem.path("keyword").asText()
                                + " " + problem.path("pointer").asText() + " " + problem.path("location").asText());
                        }
                    }
                } else {
                    collect(output, field.getValue(), described);
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                collect(output, element, described);
            }
        }
    }
}
