package org.mockserver.templates.engine;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.model.HttpResponseDTO;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateEngine;
import org.mockserver.templates.engine.velocity.VelocityTemplateEngine;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * The {@code regex} template helper uses the regex matching timeout of the engine's configuration.
 */
public class RegexTemplateHelperTimeoutTest {

    // a plain linear search over this many characters takes well over a millisecond
    private static final HttpRequest LONG_BODY_REQUEST = request().withBody("a".repeat(1 << 24) + "z");

    @Test
    public void velocityRegexHelperUsesTheEngineConfigurationTimeout() {
        String template = "{\"statusCode\": 200, \"body\": \"$regex.matches($request.body, '[z]')\"}";

        assertThat("control: with no timeout the helper matches", body(velocity(0L).executeTemplate(template, LONG_BODY_REQUEST, HttpResponseDTO.class)), is("true"));
        assertThat("a helper regex that exceeds the engine timeout does not match", body(velocity(1L).executeTemplate(template, LONG_BODY_REQUEST, HttpResponseDTO.class)), is("false"));
    }

    @Test
    public void javaScriptRegexHelperUsesTheEngineConfigurationTimeout() {
        String template = "return { statusCode: 200, body: String(regex.matches(request.body, '[z]')) };";

        assertThat("control: with no timeout the helper matches", body(javaScript(0L).executeTemplate(template, LONG_BODY_REQUEST, HttpResponseDTO.class)), is("true"));
        assertThat("a helper regex that exceeds the engine timeout does not match", body(javaScript(1L).executeTemplate(template, LONG_BODY_REQUEST, HttpResponseDTO.class)), is("false"));
    }

    private static String body(HttpResponse response) {
        return response.getBodyAsString();
    }

    private static VelocityTemplateEngine velocity(long regexMatchingTimeoutMillis) {
        Configuration configuration = configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis);
        return new VelocityTemplateEngine(new MockServerLogger(configuration, RegexTemplateHelperTimeoutTest.class), configuration);
    }

    private static JavaScriptTemplateEngine javaScript(long regexMatchingTimeoutMillis) {
        Configuration configuration = configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis);
        return new JavaScriptTemplateEngine(new MockServerLogger(configuration, RegexTemplateHelperTimeoutTest.class), configuration);
    }
}
