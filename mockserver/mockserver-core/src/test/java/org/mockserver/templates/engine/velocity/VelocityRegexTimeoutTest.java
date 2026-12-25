package org.mockserver.templates.engine.velocity;

import org.junit.Assume;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.serialization.model.HttpResponseDTO;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * The regex methods of {@link String} that a Velocity template calls directly, whatever argument types
 * it passes, and the template
 * {@code jsonPath} helper's {@code =~} filters, run under the engine configuration's regex matching
 * timeout, with or without the class-loading sandbox.
 */
public class VelocityRegexTimeoutTest {

    // a plain linear scan over this many characters takes well over a millisecond
    private static final int LENGTH = 1 << 24;
    private static final HttpRequest LONG_BODY_REQUEST = request().withBody("a".repeat(LENGTH) + "z");
    private static final HttpRequest LONG_JSON_REQUEST = request().withBody("{\"items\": [{\"name\": \"" + "a".repeat(LENGTH) + "z\"}]}");

    @Test
    public void stringMatchesUsesTheEngineConfigurationTimeout() {
        String template = template("$request.body.matches('a*z')");
        for (boolean sandboxed : new boolean[]{true, false}) {
            assertThat("control: with no timeout the body matches", render(0L, sandboxed, template, LONG_BODY_REQUEST), is("true"));
            assertThat("a String.matches that exceeds the timeout does not match", render(1L, sandboxed, template, LONG_BODY_REQUEST), is("false"));
        }
    }

    @Test
    public void stringReplaceAllAndReplaceFirstLeaveTheStringUnchangedOnceTheTimeoutPasses() {
        for (String method : new String[]{"replaceAll", "replaceFirst"}) {
            String template = template("$request.body." + method + "('a*z', 'x').length()");
            assertThat("control: with no timeout the body is replaced", render(0L, true, template, LONG_BODY_REQUEST), is("1"));
            assertThat("a " + method + " that exceeds the timeout returns the body unchanged", render(1L, true, template, LONG_BODY_REQUEST), is(String.valueOf(LENGTH + 1)));
        }
    }

    @Test
    public void stringSplitReturnsTheWholeStringOnceTheTimeoutPasses() {
        String template = template("#foreach($part in $request.body.split('[z]'))$part.length()#end");
        assertThat("control: with no timeout the body is split", render(0L, true, template, LONG_BODY_REQUEST), is(String.valueOf(LENGTH)));
        assertThat("a split that exceeds the timeout returns the whole body", render(1L, true, template, LONG_BODY_REQUEST), is(String.valueOf(LENGTH + 1)));

        String withLimit = template("#foreach($part in $request.body.split('[z]', 2))$part.length()#end");
        assertThat("control: with no timeout the body is split", render(0L, true, withLimit, LONG_BODY_REQUEST), is(String.valueOf(LENGTH) + "0"));
        assertThat("a split that exceeds the timeout returns the whole body", render(1L, true, withLimit, LONG_BODY_REQUEST), is(String.valueOf(LENGTH + 1)));
    }

    @Test
    public void regexMethodsGivenNonStringArgumentsStillUseTheTimeout() {
        String replace = template("$request.body.replaceAll('a*z', 1).length()");
        assertThat("control: with no timeout the body is replaced", render(0L, true, replace, LONG_BODY_REQUEST), is("1"));
        assertThat("a replaceAll given a number that exceeds the timeout returns the body unchanged", render(1L, true, replace, LONG_BODY_REQUEST), is(String.valueOf(LENGTH + 1)));

        String split = template("#foreach($part in $request.body.split('[z]', '2'))$part.length()#end");
        assertThat("control: with no timeout the body is split", render(0L, true, split, LONG_BODY_REQUEST), is(String.valueOf(LENGTH) + "0"));
        assertThat("a split given a text limit that exceeds the timeout returns the whole body", render(1L, true, split, LONG_BODY_REQUEST), is(String.valueOf(LENGTH + 1)));
    }

    @Test
    public void stringSplitWithDelimitersReturnsTheWholeStringOnceTheTimeoutPasses() {
        Assume.assumeTrue("String.splitWithDelimiters needs Java 21", Runtime.version().feature() >= 21);
        String template = template("$request.body.splitWithDelimiters('a*z', 0).size()");
        assertThat("control: with no timeout the body is split", render(0L, true, template, LONG_BODY_REQUEST), is("2"));
        assertThat("a splitWithDelimiters that exceeds the timeout returns the whole body", render(1L, true, template, LONG_BODY_REQUEST), is("1"));
    }

    @Test
    public void laterJdkStringMethodsWhoseArgumentIsNotARegexStillRender() {
        Assume.assumeTrue("String.equalsFoldCase needs a later JDK", Runtime.version().feature() >= 21 && hasStringMethod("equalsFoldCase"));
        assertThat(render(5_000L, true, template("$request.body.equalsFoldCase('[X') $request.body.equalsFoldCase('X-Y')"), request().withBody("x-y")),
            is("false true"));
    }

    private static boolean hasStringMethod(String name) {
        try {
            String.class.getMethod(name, String.class);
            return true;
        } catch (NoSuchMethodException absent) {
            return false;
        }
    }

    @Test
    public void ordinaryStringMethodsAndSmallInputsAreUnchanged() {
        HttpRequest request = request().withPath("/a/b,c").withBody("x-y");
        assertThat(render(5_000L, true, template("$request.path.split(',').size() $request.path.split('/').size() $request.body.replaceAll('-', '+') $request.body.matches('x.y') $request.body.length()"), request),
            is("2 3 x+y true 3"));
        assertThat(render(1L, true, template("$request.body.indexOf('y') $request.body.startsWith('x') $request.body.concat('z') $request.body.replace('-', '+')"), request),
            is("2 true x-yz x+y"));
    }

    @Test
    public void anInvalidRegexStillFailsTheRender() {
        assertThrows(RuntimeException.class, () -> render(5_000L, true, template("$request.body.matches('[')"), request().withBody("x")));
    }

    @Test
    public void jsonPathRegexFilterUsesTheConfigurationTimeout() {
        String template = template("#if($jsonPath.find('$.items[?(@.name =~ /a*z/)]') == '')none#{else}found#end");
        assertThat("control: with no timeout the filter selects the item", render(0L, true, template, LONG_JSON_REQUEST), is("found"));
        assertThat("a filter that exceeds the timeout selects nothing", render(1L, true, template, LONG_JSON_REQUEST), is("none"));
    }

    @Test
    public void jsonPathRegexFilterUsesTheEngineConfigurationTimeoutWhateverTheLogger() {
        String template = template("#if($jsonPath.find('$.items[?(@.name =~ /a*z/)]') == '')none#{else}found#end");
        Configuration configuration = configuration().regexMatchingTimeoutMillis(1L);
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration);
        assertThat("a filter that exceeds the engine's timeout selects nothing",
            engine.executeTemplate(template, LONG_JSON_REQUEST, HttpResponseDTO.class).getBodyAsString(), is("none"));
    }

    private static String template(String body) {
        return "{\"statusCode\": 200, \"body\": \"" + body + "\"}";
    }

    private static String render(long regexMatchingTimeoutMillis, boolean sandboxed, String template, HttpRequest request) {
        Configuration configuration = configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis).velocityDisallowClassLoading(sandboxed);
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(configuration, VelocityRegexTimeoutTest.class), configuration);
        return engine.executeTemplate(template, request, HttpResponseDTO.class).getBodyAsString();
    }
}
