package org.mockserver.mock;

import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatchDifferenceFormatter;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.MediaType;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemJson;
import org.mockserver.verify.Verification;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.Cookie.cookie;
import static org.mockserver.model.Cookie.schemaCookie;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.Header.schemaHeader;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.Parameter.schemaParam;
import static org.mockserver.model.ParameterBody.params;
import static org.mockserver.model.XmlBody.xml;
import static org.mockserver.model.XmlSchemaBody.xmlSchema;
import static org.mockserver.verify.VerificationTimes.atLeast;

/**
 * Every kind of schema constraint on a masked value, in each place a value can be (a JSON, XML or form body, a header, a
 * query parameter, a cookie): the report of a mismatch (the opt-in 404 diagnostic and the verification failure) gives
 * exactly the problems of the real match, with the same kind, pointer, location and count whether the value is masked
 * or not, and shows the value nowhere.
 */
@RunWith(Parameterized.class)
public class MaskedMismatchConstraintMatrixTest {

    private static final String SECRET = "s3cr3t-value";
    private static final String SHORT_SECRET = "zq9";
    private static final Scheduler scheduler = new Scheduler(configuration(), new MockServerLogger());
    private static final Pattern ERROR_COUNT = Pattern.compile("(\\d+) errors?:");

    @Parameterized.Parameters(name = "{0}, redactSecretsInLog: {5}")
    public static Collection<Object[]> cases() {
        List<Object[]> cases = new ArrayList<>();
        for (boolean redactSecretsInLog : new boolean[]{false, true}) {
            // JSON body, a configured field
            cases.add(jsonCase("json type", "{\"password\":{\"type\":\"integer\"}}", "\"" + SECRET + "\"", redactSecretsInLog));
            cases.add(jsonCase("json format", "{\"password\":{\"type\":\"string\",\"format\":\"email\"}}", "\"" + SECRET + "\"", redactSecretsInLog));
            cases.add(jsonCase("json minLength", "{\"password\":{\"type\":\"string\",\"minLength\":40}}", "\"" + SECRET + "\"", redactSecretsInLog));
            cases.add(jsonCase("json maxLength", "{\"password\":{\"type\":\"string\",\"maxLength\":2}}", "\"" + SECRET + "\"", redactSecretsInLog));
            cases.add(jsonCase("json short maxLength", "{\"password\":{\"type\":\"string\",\"maxLength\":1}}", "\"" + SHORT_SECRET + "\"", redactSecretsInLog, SHORT_SECRET));
            cases.add(jsonCase("json pattern", "{\"password\":{\"type\":\"string\",\"pattern\":\"^[0-9]+$\"}}", "\"" + SECRET + "\"", redactSecretsInLog));
            cases.add(jsonCase("json enum", "{\"password\":{\"enum\":[\"first-allowed\",\"second-allowed\"]}}", "\"" + SECRET + "\"", redactSecretsInLog));
            cases.add(jsonCase("json const", "{\"password\":{\"const\":\"only-allowed\"}}", "\"" + SECRET + "\"", redactSecretsInLog));
            cases.add(jsonCase("json minimum", "{\"password\":{\"type\":\"integer\",\"minimum\":99999999}}", "31415926", redactSecretsInLog, "31415926"));
            cases.add(jsonCase("json maximum", "{\"password\":{\"type\":\"integer\",\"maximum\":10}}", "31415926", redactSecretsInLog, "31415926"));
            cases.add(jsonCase("json required", "{\"password\":{\"type\":\"object\",\"required\":[\"outer\"]}}", "{\"inner\":\"" + SECRET + "\"}", redactSecretsInLog));
            cases.add(jsonCase("json array items", "{\"password\":{\"type\":\"array\",\"minItems\":3,\"items\":{\"type\":\"integer\"}}}", "[\"" + SECRET + "\",\"" + SECRET + "-2\"]", redactSecretsInLog));
            cases.add(jsonCase("json object field", "{\"password\":{\"type\":\"object\",\"properties\":{\"inner\":{\"type\":\"string\",\"maxLength\":2}}}}", "{\"inner\":\"" + SECRET + "\"}", redactSecretsInLog));
            cases.add(new Object[]{"json copied credential", "password",
                request("/login").withMethod("POST").withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"string\",\"maxLength\":2}}}")),
                request("/login").withMethod("POST").withBody(json("{\"password\":\"" + SECRET + "\",\"note\":\"" + SECRET + " copied\"}")),
                new String[]{SECRET}, redactSecretsInLog});
            // XML body, a configured element
            cases.add(xmlCase("xml minLength", "<xs:minLength value=\"40\"/>", redactSecretsInLog));
            cases.add(xmlCase("xml pattern", "<xs:pattern value=\"[0-9]+\"/>", redactSecretsInLog));
            cases.add(xmlCase("xml enumeration", "<xs:enumeration value=\"only-allowed\"/>", redactSecretsInLog));
            // form body, a configured field
            cases.add(new Object[]{"form minLength", "password",
                request("/login").withMethod("POST").withBody(params(schemaParam("password", "{\"type\":\"string\",\"minLength\":40}"))),
                request("/login").withMethod("POST").withHeader("Content-Type", MediaType.APPLICATION_FORM_URLENCODED.toString()).withBody("password=" + SECRET + "&name=alice"),
                new String[]{SECRET}, redactSecretsInLog});
            cases.add(new Object[]{"form json schema", "password",
                request("/login").withMethod("POST").withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\",\"pattern\":\"^[0-9]+$\"}}}")),
                request("/login").withMethod("POST").withHeader("Content-Type", MediaType.APPLICATION_FORM_URLENCODED.toString()).withBody("password=" + SECRET + "&name=alice"),
                new String[]{SECRET}, redactSecretsInLog});
            // a credential header, query parameter and cookie, masked by their names
            for (String[] constraint : new String[][]{
                {"type", "{\"type\":\"integer\"}"},
                {"format", "{\"type\":\"string\",\"format\":\"email\"}"},
                {"minLength", "{\"type\":\"string\",\"minLength\":40}"},
                {"maxLength", "{\"type\":\"string\",\"maxLength\":2}"},
                {"pattern", "{\"type\":\"string\",\"pattern\":\"^[0-9]+$\"}"},
                {"enum", "{\"enum\":[\"first-allowed\",\"second-allowed\"]}"},
                {"const", "{\"const\":\"only-allowed\"}"}
            }) {
                cases.add(new Object[]{"header " + constraint[0], "",
                    request("/login").withMethod("POST").withHeader(schemaHeader("X-Api-Key", constraint[1])),
                    request("/login").withMethod("POST").withHeader(header("X-Api-Key", SECRET)),
                    new String[]{SECRET}, redactSecretsInLog});
                cases.add(new Object[]{"query " + constraint[0], "",
                    request("/login").withMethod("POST").withQueryStringParameter(schemaParam("api_key", constraint[1])),
                    request("/login").withMethod("POST").withQueryStringParameter(param("api_key", SECRET)),
                    new String[]{SECRET}, redactSecretsInLog});
                cases.add(new Object[]{"cookie " + constraint[0], "",
                    request("/login").withMethod("POST").withCookie(schemaCookie("session", constraint[1])),
                    request("/login").withMethod("POST").withCookie(cookie("session", SECRET)),
                    new String[]{SECRET}, redactSecretsInLog});
            }
        }
        return cases;
    }

    private static Object[] jsonCase(String name, String properties, String value, boolean redactSecretsInLog, String... secrets) {
        return new Object[]{name, "password",
            request("/login").withMethod("POST").withBody(jsonSchema("{\"type\":\"object\",\"properties\":" + properties + "}")),
            request("/login").withMethod("POST").withBody(json("{\"password\":" + value + ",\"name\":\"alice\"}")),
            secrets.length == 0 ? new String[]{SECRET} : secrets, redactSecretsInLog};
    }

    private static Object[] xmlCase(String name, String facet, boolean redactSecretsInLog) {
        String schema = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"login\"><xs:complexType><xs:sequence>"
            + "<xs:element name=\"password\"><xs:simpleType><xs:restriction base=\"xs:string\">" + facet + "</xs:restriction></xs:simpleType></xs:element>"
            + "<xs:element name=\"name\" type=\"xs:string\"/></xs:sequence></xs:complexType></xs:element></xs:schema>";
        return new Object[]{name, "password",
            request("/login").withMethod("POST").withBody(xmlSchema(schema)),
            request("/login").withMethod("POST").withHeader("Content-Type", "application/xml").withBody(xml("<login><password>" + SECRET + "</password><name>alice</name></login>")),
            new String[]{SECRET}, redactSecretsInLog};
    }

    private final String bodyFields;
    private final HttpRequest expected;
    private final HttpRequest received;
    private final String[] secrets;
    private final boolean redactSecretsInLog;

    public MaskedMismatchConstraintMatrixTest(String name, String bodyFields, HttpRequest expected, HttpRequest received, String[] secrets, boolean redactSecretsInLog) {
        this.bodyFields = bodyFields;
        this.expected = expected;
        this.received = received;
        this.secrets = secrets;
        this.redactSecretsInLog = redactSecretsInLog;
    }

    @AfterClass
    public static void stopScheduler() {
        scheduler.shutdown();
    }

    @Test
    public void shouldShowTheRealProblemsAndNoValueInTheNotFoundDiagnostic() throws Exception {
        Shown masked = notFoundDiagnostic(bodyFields);

        assertThat("the real match finds a problem", masked.raw, not(empty()));
        assertThat(masked.text, described(masked.shown), is(described(masked.raw)));
        for (String secret : secrets) {
            assertThat(masked.text, not(containsString(secret)));
            assertThat(masked.text, not(containsString("found " + secret.length())));
        }
        if (!bodyFields.isEmpty()) {
            Shown unmasked = notFoundDiagnostic("");
            assertThat(described(masked.shown), is(described(unmasked.shown)));
        }
    }

    @Test
    public void shouldCountTheRealProblemsAndShowNoValueInTheVerificationFailure() {
        String masked = verificationFailure(bodyFields);

        for (String secret : secrets) {
            assertThat(masked, not(containsString(secret)));
            assertThat(masked, not(containsString("found " + secret.length())));
        }
        assertThat(masked, errorCounts(masked), not(empty()));
        if (!bodyFields.isEmpty()) {
            assertThat(masked, errorCounts(masked), is(errorCounts(verificationFailure(""))));
        }
    }

    private Shown notFoundDiagnostic(String fields) throws Exception {
        Configuration configuration = configuration().logLevel(Level.WARN).redactSecretsInLog(redactSecretsInLog).fixtureBodyRedactFields(fields);
        MockServerLogger logger = new MockServerLogger(configuration, MaskedMismatchConstraintMatrixTest.class);
        HttpState httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        try {
            httpState.add(new Expectation(expected).withId("login").thenRespond(response()));
            RequestMatchers requestMatchers = httpState.getRequestMatchers();
            RequestMatchers.ClosestMatchHint hint = requestMatchers.findClosestMatchHint(received, true);
            RequestMatchers.ClosestMatchHint shown = requestMatchers.masked(received, hint);
            StringBuilder text = new StringBuilder(MatchDifferenceFormatter.formatDifferences(shown.getDifferences()));
            com.fasterxml.jackson.databind.node.ObjectNode json = ObjectMapperFactory.createObjectMapper().createObjectNode();
            SchemaProblemJson.addTo(ObjectMapperFactory.createObjectMapper(), json, shown.getSchemaProblems(), UnaryOperator.identity());
            text.append(json);
            return new Shown(problems(hint.getSchemaProblems()), problems(shown.getSchemaProblems()), text.toString());
        } finally {
            httpState.stop();
        }
    }

    private String verificationFailure(String fields) {
        Configuration configuration = configuration().redactSecretsInLog(redactSecretsInLog).fixtureBodyRedactFields(fields);
        MockServerEventLog eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler, true);
        try {
            eventLog.add(new LogEntry().setHttpRequest(received).setType(RECEIVED_REQUEST));
            CompletableFuture<String> result = new CompletableFuture<>();
            eventLog.verify(Verification.verification().withRequest(expected).withTimes(atLeast(1)), result::complete);
            return result.get(10, SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            eventLog.stop();
        }
    }

    private static List<SchemaProblem> problems(Map<String, List<SchemaProblem>> byField) {
        List<SchemaProblem> problems = new ArrayList<>();
        byField.values().forEach(problems::addAll);
        return problems;
    }

    private static List<String> described(List<SchemaProblem> problems) {
        List<String> described = new ArrayList<>();
        for (SchemaProblem problem : problems) {
            described.add(problem.getKind() + " " + problem.getKeyword() + " " + problem.getPointer() + " " + problem.getLocation());
        }
        return described;
    }

    private static List<String> errorCounts(String text) {
        List<String> counts = new ArrayList<>();
        Matcher count = ERROR_COUNT.matcher(text);
        while (count.find()) {
            counts.add(count.group());
        }
        return counts;
    }

    private static final class Shown {
        private final List<SchemaProblem> raw;
        private final List<SchemaProblem> shown;
        private final String text;

        private Shown(List<SchemaProblem> raw, List<SchemaProblem> shown, String text) {
            this.raw = raw;
            this.shown = shown;
            this.text = text;
        }
    }
}
