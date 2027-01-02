package org.mockserver.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.action.http.HttpResponseClassCallbackActionHandlerTest;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpRequestModifier;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpTemplate;
import org.mockserver.model.RegexBody;
import org.mockserver.responsewriter.ControlPlaneFailureResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.server.initialize.ExpectationInitializerLoader;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateEngine;
import org.mockserver.validator.SchemaProblem;
import org.slf4j.event.Level;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.core.Is.is;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpClassCallback.callback;
import static org.mockserver.model.HttpOverrideForwardedRequest.forwardOverriddenRequest;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.HttpTemplate.template;

/**
 * An expectation whose action can never work is refused when it is saved; one that might work later is saved with a
 * lint warning. Each refusal is also checked against the serving path, so the check cannot refuse what would work.
 */
public class ExpectationCompileCheckTest {

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private final ExpectationSerializer expectationSerializer = new ExpectationSerializer(new MockServerLogger());
    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();
    private HttpState httpState;

    @Before
    public void setUp() {
        Configuration configuration = configuration().logLevel(Level.WARN);
        MockServerLogger logger = new MockServerLogger(configuration, ExpectationCompileCheckTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
    }

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    // ---- refused: can never work ----

    @Test
    public void shouldRefuseAVelocityTemplateThatDoesNotParseWithItsLocationAndPointer() throws Exception {
        Expectation expectation = new Expectation(request("/velocity")).thenRespond(template(HttpTemplate.TemplateType.VELOCITY, "{\n  \"statusCode\": 200,\n  #if($request.path == \"/velocity\")\n  \"body\": \"x\"\n}"));

        JsonNode error = refused(expectation);

        JsonNode problem = error.path("problems").get(0);
        assertThat(error.path("kind").asText(), is("INVALID_EXPECTATION"));
        assertThat(problem.path("location").asText(), is("$.httpResponseTemplate.template"));
        assertThat(problem.path("pointer").asText(), is("/httpResponseTemplate/template"));
        assertThat(problem.path("message").asText(), containsString("the Velocity template does not parse at line "));
        assertThat(problem.path("hint").asText(), containsString("#end"));
        assertThat("the template's text is never quoted", error.toString(), not(containsString("$request.path")));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(0));
    }

    @Test
    public void shouldSaveVelocityTemplatesThatParseIncludingTheCustomDirectivesAndAParseOfAMissingFile() throws Exception {
        for (String valid : new String[]{
            "{ \"statusCode\": 200 }",
            "#ifnull($request.body){ \"statusCode\": 204 }#end",
            "#foreach($i in [1..2])$i#end{ \"statusCode\": 200 }",
            "#macro(status)200#end{ \"statusCode\": #status() }",
            "#define($body)x#end#set($missing = \"a\"){ \"statusCode\": 200 }",
            "#parse(\"no-such-file-anywhere.vm\"){ \"statusCode\": 200 }"
        }) {
            assertThat(valid, put(new Expectation(request("/valid")).thenRespond(template(HttpTemplate.TemplateType.VELOCITY, valid))).getStatusCode(), is(201));
        }
    }

    @Test
    public void shouldRefuseAMustacheTemplateWithAnUnclosedSectionAndSaveOneWithAPartial() throws Exception {
        JsonNode error = refused(new Expectation(request("/mustache")).thenRespond(template(HttpTemplate.TemplateType.MUSTACHE, "{\n\"statusCode\": 200,\n\"body\": \"{{#request.headers}}x\"\n}")));

        JsonNode problem = error.path("problems").get(0);
        assertThat(problem.path("pointer").asText(), is("/httpResponseTemplate/template"));
        assertThat(problem.path("message").asText(), containsString("the Mustache template does not parse"));

        assertThat(put(new Expectation(request("/partial")).thenRespond(template(HttpTemplate.TemplateType.MUSTACHE, "{ \"statusCode\": 200, \"body\": \"{{> no-such-partial}}\" }"))).getStatusCode(), is(201));
    }

    @Test
    public void shouldRefuseAForwardTemplateAndAForwardedResponseTemplateThatDoNotParse() throws Exception {
        JsonNode forward = refused(new Expectation(request("/forward")).thenForward(template(HttpTemplate.TemplateType.VELOCITY, "#if(")));
        assertThat(forward.path("problems").get(0).path("pointer").asText(), is("/httpForwardTemplate/template"));

        JsonNode override = refused(new Expectation(request("/override")).thenForward(forwardOverriddenRequest(request("/upstream"))
            .withResponseTemplate(template(HttpTemplate.TemplateType.MUSTACHE, "{{#a}}"))));
        assertThat(override.path("problems").get(0).path("location").asText(), is("$.httpOverrideForwardedRequest.responseTemplate.template"));
        assertThat(override.path("problems").get(0).path("pointer").asText(), is("/httpOverrideForwardedRequest/responseTemplate/template"));
    }

    @Test
    public void shouldRefuseAJavaScriptTemplateThatDoesNotParse() throws Exception {
        assumeTrue("GraalJS is on the classpath", JavaScriptTemplateEngine.isPolyglotAvailable());

        JsonNode error = refused(new Expectation(request("/js")).thenRespond(template(HttpTemplate.TemplateType.JAVASCRIPT, "return {\n  statusCode: 200,\n  body: 'x'\n;")));

        assertThat(error.path("problems").get(0).path("message").asText(), containsString("the JavaScript template does not parse"));
        assertThat(put(new Expectation(request("/js")).thenRespond(template(HttpTemplate.TemplateType.JAVASCRIPT, "return { statusCode: 200, body: 'x' };"))).getStatusCode(), is(201));
    }

    @Test
    public void shouldRefuseAPathModifierWhoseRegexDoesNotCompile() throws Exception {
        JsonNode error = refused(new Expectation(request("/modify")).thenForward(forwardOverriddenRequest(request("/upstream"))
            .withRequestModifier(new HttpRequestModifier().withPath("^/(a", "/b"))));

        JsonNode problem = error.path("problems").get(0);
        assertThat(problem.path("pointer").asText(), is("/httpOverrideForwardedRequest/requestModifier/path/regex"));
        assertThat(problem.path("message").asText(), containsString("the regex does not compile: Unclosed group"));
    }

    @Test
    public void shouldRefuseTheWholeBatchAndLocateTheEntryThatCanNeverWork() throws Exception {
        Expectation good = new Expectation(request("/good")).thenRespond(response("ok"));
        Expectation bad = new Expectation(request("/bad")).thenRespond(template(HttpTemplate.TemplateType.VELOCITY, "#foreach($i in [1..2])"));

        JsonNode error = refused(good, bad);

        assertThat(error.path("message").asText(), containsString("none of the 2 expectations was saved, because 1 can never work as written"));
        assertThat(error.path("problems").get(0).path("location").asText(), is("$[1].httpResponseTemplate.template"));
        assertThat(error.path("problems").get(0).path("pointer").asText(), is("/1/httpResponseTemplate/template"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(0));
    }

    @Test
    public void shouldNotReadATemplateFileWhenSaving() throws Exception {
        HttpTemplate fromFile = template(HttpTemplate.TemplateType.VELOCITY).withTemplateFile(new File(tempFolder.getRoot(), "not-there.vm").getAbsolutePath());

        assertThat(put(new Expectation(request("/file")).thenRespond(fromFile)).getStatusCode(), is(201));
    }

    @Test
    public void shouldThrowTheSameRefusalForAnInProcessAdd() {
        Expectation bad = new Expectation(request("/bad")).thenRespond(template(HttpTemplate.TemplateType.MUSTACHE, "{{/closed}}"));

        MockServerErrorException refusal = assertThrows(MockServerErrorException.class, () -> httpState.add(bad));

        SchemaProblem problem = refusal.getError().getProblems().get(0);
        assertThat(problem.getPointer(), is("/httpResponseTemplate/template"));
    }

    @Test
    public void shouldLoadTheGoodExpectationsOfAnInitializationFileAndSkipOnlyTheOneThatCanNeverWork() throws Exception {
        Expectation good = new Expectation(request("/good")).withId("good").thenRespond(response("ok"));
        Expectation bad = new Expectation(request("/bad")).withId("bad").thenRespond(template(HttpTemplate.TemplateType.VELOCITY, "#if($a)"));
        File file = tempFolder.newFile("init.json");
        Files.write(file.toPath(), expectationSerializer.serialize(good, bad).getBytes(StandardCharsets.UTF_8));

        new ExpectationInitializerLoader(configuration().initializationJsonPath(file.getAbsolutePath()), new MockServerLogger(), httpState.getRequestMatchers());

        List<String> ids = new ArrayList<>();
        httpState.getRequestMatchers().retrieveActiveExpectations(null).forEach(expectation -> ids.add(expectation.getId()));
        assertThat(ids.size(), is(1));
        assertThat(ids, hasItem("good"));
    }

    // ---- warned: might work later, or still works as plain text ----

    @Test
    public void shouldReportAnExpectationThatCanNeverWorkAsInvalidWhenLinted() throws Exception {
        Expectation expectation = new Expectation(request("/lint")).thenRespond(template(HttpTemplate.TemplateType.MUSTACHE, "{{#open}}\n\"body\": 1"));

        // the section that is never closed is located where it opens
        List<String> messages = lintMessages(expectation, "INVALID_EXPECTATION");

        assertThat(messages.size(), is(1));
        assertThat(messages.get(0), is("not a valid expectation, so PUT /mockserver/expectation would reject it: $.httpResponseTemplate.template: the Mustache template does not parse at line 1"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(0));
    }

    @Test
    public void shouldSaveAPathThatIsNotAValidRegexWithAWarningAndStillMatchItAsText() throws Exception {
        Expectation expectation = new Expectation(request().withPath("/a([").withHeader("x-id", "[abc")).thenRespond(response("literal"));

        HttpResponse saved = put(expectation);

        assertThat(saved.getStatusCode(), is(201));
        assertThat(saved.getFirstHeader(ExpectationLinter.LINT_WARNINGS_HEADER), is("2"));
        List<String> messages = lintMessages(expectation, "REGEX_INVALID");
        assertThat(messages.toString(), messages.size(), is(2));
        assertThat(messages.get(0), containsString("path value \"/a([\" is not a valid regular expression (Unclosed character class near index 3), so it only matches that text exactly as written"));
        assertThat(httpState.firstMatchingExpectation(request().withPath("/a([").withHeader("x-id", "[abc")), notNullValue());
    }

    @Test
    public void shouldWarnOfARegexBodyThatDoesNotCompileButNotOfValidOrLiteralValues() throws Exception {
        assertThat(lintMessages(new Expectation(request().withPath("/x").withBody(new RegexBody("a(b"))).thenRespond(response()), "REGEX_INVALID").size(), is(1));
        assertThat(lintMessages(new Expectation(request().withPath("/users/[0-9]+").withHeader("x-id", "abc")).thenRespond(response()), "REGEX_INVALID").size(), is(0));
    }

    @Test
    public void shouldSaveAClassCallbackWhoseClassIsMissingOrOfTheWrongTypeWithAWarning() throws Exception {
        Expectation missing = new Expectation(request("/missing")).thenRespond(callback("org.example.NotOnTheClasspath"));
        Expectation wrongType = new Expectation(request("/wrong")).thenForward(callback("java.lang.String"));
        Expectation valid = new Expectation(request("/valid")).thenRespond(callback(HttpResponseClassCallbackActionHandlerTest.TestCallback.class.getName()));

        assertThat(put(missing).getStatusCode(), is(201));
        assertThat(lintMessages(missing, "CALLBACK_CLASS_NOT_FOUND").get(0), containsString("class \"org.example.NotOnTheClasspath\" is not on MockServer's classpath, so each matching request fails until it is added"));
        assertThat(lintMessages(wrongType, "CALLBACK_CLASS_WRONG_TYPE").get(0), containsString("does not implement org.mockserver.mock.action.ExpectationForwardCallback"));
        assertThat(lintMessages(valid, "CALLBACK_CLASS_NOT_FOUND").size(), is(0));
        assertThat(lintMessages(valid, "CALLBACK_CLASS_WRONG_TYPE").size(), is(0));
    }

    // ---- helpers ----

    private JsonNode refused(Expectation... expectations) throws Exception {
        HttpResponse response = handle(request("/mockserver/expectation").withMethod("PUT").withHeader("Accept", "application/json")
            .withBody(expectations.length == 1 ? expectationSerializer.serialize(expectations[0]) : expectationSerializer.serialize(expectations)));
        assertThat(response.getBodyAsString(), response.getStatusCode(), is(400));
        return objectMapper.readTree(response.getBodyAsString());
    }

    private HttpResponse put(Expectation expectation) {
        HttpResponse response = handle(request("/mockserver/expectation").withMethod("PUT").withBody(expectationSerializer.serialize(expectation)));
        return response;
    }

    private List<String> lintMessages(Expectation expectation, String rule) throws Exception {
        HttpResponse response = handle(request("/mockserver/lint").withMethod("PUT").withBody(expectationSerializer.serialize(new Expectation[]{expectation})));
        assertThat(response.getBodyAsString(), response.getStatusCode(), is(200));
        List<String> messages = new ArrayList<>();
        objectMapper.readTree(response.getBodyAsString()).path("issues").forEach(issue -> {
            if (rule.equals(issue.path("rule").asText())) {
                messages.add(issue.path("message").asText());
            }
        });
        return messages;
    }

    private HttpResponse handle(HttpRequest request) {
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        try {
            assertThat(httpState.handle(request, responseWriter, false), is(true));
        } catch (Throwable throwable) {
            // as every frontend answers a control-plane request whose handling threw
            ControlPlaneFailureResponse.write(new MockServerLogger(), responseWriter, request, throwable);
        }
        assertThat("a response", responseWriter.response, notNullValue());
        return responseWriter.response;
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
}
