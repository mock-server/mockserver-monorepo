package org.mockserver.mock.action.http;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpTemplate;
import org.mockserver.serialization.model.HttpResponseDTO;
import org.mockserver.templates.engine.TemplateEvaluationException;
import org.mockserver.templates.engine.javascript.JavaScriptEngineUnavailableException;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateTimeoutException;
import org.mockserver.templates.engine.velocity.VelocityTemplateEngine;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.fail;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * The text body of the 500 that answers a failed template unless templateFailureAsServerError is false.
 */
public class TemplateFailureExceptionTest {

    private final HttpRequest request = request().withPath("/somePath");

    @Test
    public void shouldSplitATimeoutIntoItsSummaryAndFix() {
        TemplateFailureException failure = new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response",
            new JavaScriptTemplateTimeoutException("JavaScript template execution exceeded the configured timeout of 5ms and was stopped; increase it", null));

        assertThat(failure.getSummary(), is("JAVASCRIPT response template exceeded the configured timeout of 5ms and was stopped"));
        assertThat(failure.getFix(), is("increase it"));
    }

    @Test
    public void shouldNotFailOnATimeoutWhoseSeparatorComesBeforeExceeded() {
        TemplateFailureException failure = new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response",
            new JavaScriptTemplateTimeoutException("stopped; the template exceeded its time", null));

        assertThat(failure.getSummary(), is("JAVASCRIPT response template failed"));
        assertThat(failure.getFix(), nullValue());
    }

    @Test
    public void shouldNotTreatRequestTextQuotedByTheEngineWrapperAsAnAccessRefusal() {
        RuntimeException wrapped = TemplateEvaluationException.transformFailure(new IllegalStateException("TypeError: x is not a function"), "return x();",
            request().withPath("/a is not available while controlPlaneNamespaceMapping is set"), null, null, null, false);

        assertThat(new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response", wrapped).isAccessRefused(), is(false));
    }

    @Test
    public void shouldTreatAnEngineRefusalAsAnAccessRefusal() {
        RuntimeException wrapped = TemplateEvaluationException.transformFailure(new UnsupportedOperationException("$json.read is not available while controlPlaneNamespaceMapping is set, because it reads a server file"), "$json.read('x')",
            request(), null, null, null, false);

        assertThat(new TemplateFailureException(HttpTemplate.TemplateType.VELOCITY, "response", wrapped).isAccessRefused(), is(true));
    }

    @Test
    public void shouldTellTheClientToAddGraalJsWhenTheEngineIsMissing() {
        TemplateFailureException failure = new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response", new RuntimeException("wrapped", new JavaScriptEngineUnavailableException()));

        assertThat(failure.getSummary(), is("JAVASCRIPT response template could not run because the GraalJS engine is not on MockServer's classpath"));
        assertThat(failure.getFix(), is("add the org.graalvm.polyglot:js (or js-community) dependency, or use the Velocity or Mustache template engine"));
        assertThat(failure.isAccessRefused(), is(false));
    }

    @Test
    public void shouldNotGiveAFixForAnEngineFailure() {
        assertThat(new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response", new RuntimeException("TypeError: secret is not a function")).getFix(), nullValue());
    }

    @Test
    public void shouldGiveTemplateLineColumnAndHint() {
        TemplateEvaluationException failure = TemplateEvaluationException.transformFailure(
            new IllegalStateException("ReferenceError: total is not defined"), "return { body: total };", request, 2, 17, "declare total before using it", true);

        String detail = new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response", failure).getDetail();

        assertThat(detail, is("JAVASCRIPT response template failed: ReferenceError: total is not defined\n"
            + "at template line 2, column 17\n"
            + "hint: declare total before using it"));
    }

    @Test
    public void shouldGiveTemplateLineWhenEngineReportsNoColumn() {
        TemplateEvaluationException failure = TemplateEvaluationException.transformFailure(
            new IllegalStateException("Improperly closed variable"), "{{#items}", request, 4, null, null, false);

        String detail = new TemplateFailureException(HttpTemplate.TemplateType.MUSTACHE, "forward", failure).getDetail();

        assertThat(detail, is("MUSTACHE forward template failed: Improperly closed variable\nat template line 4"));
    }

    @Test
    public void shouldGiveOnlyEngineMessageWhenEngineReportsNoLocation() {
        TemplateEvaluationException failure = TemplateEvaluationException.transformFailure(
            new IllegalStateException("TEST_EXCEPTION"), "some_template", request, null, null, null, false);

        String detail = new TemplateFailureException(HttpTemplate.TemplateType.VELOCITY, "response", failure).getDetail();

        assertThat(detail, is("VELOCITY response template failed: TEST_EXCEPTION"));
    }

    @Test
    public void shouldGiveLocationOfVelocityParseError() {
        RuntimeException failure = velocityFailure("{ \"statusCode\": 200 }\n#if($request.path == '/x')");

        String detail = new TemplateFailureException(HttpTemplate.TemplateType.VELOCITY, "response", failure).getDetail();

        assertThat(detail, containsString("\nat template line 2, column "));
        assertThat(detail, not(containsString("transforming template")));
    }

    @Test
    public void shouldKeepDetailWithinMaximumLength() {
        TemplateEvaluationException failure = TemplateEvaluationException.transformFailure(
            new IllegalStateException("x".repeat(20_000)), "some_template", request, 1, 1, "y".repeat(20_000), true);

        String detail = new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response", failure).getDetail();

        assertThat(detail.length(), is(TemplateFailureException.MAX_DETAIL_LENGTH));
    }

    private RuntimeException velocityFailure(String template) {
        try {
            new VelocityTemplateEngine(new MockServerLogger(), configuration()).executeTemplate(template, request, HttpResponseDTO.class);
        } catch (RuntimeException failure) {
            return failure;
        }
        fail("the template rendered without failing");
        return null;
    }

    @Test
    public void shouldKeepDetailWithinMaximumLengthWithoutSplittingAnEmojiAtTheCut() {
        String prefix = "JAVASCRIPT response template failed: ";
        int ascii = TemplateFailureException.MAX_DETAIL_LENGTH - 4 - prefix.length();

        String detail = new TemplateFailureException(HttpTemplate.TemplateType.JAVASCRIPT, "response", new IllegalStateException("x".repeat(ascii) + "\uD83D\uDE00" + "y".repeat(100))).getDetail();

        assertThat(detail, is(prefix + "x".repeat(ascii) + "..."));
    }
}
