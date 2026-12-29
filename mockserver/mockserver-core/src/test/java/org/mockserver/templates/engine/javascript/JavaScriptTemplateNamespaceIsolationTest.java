package org.mockserver.templates.engine.javascript;

import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.serialization.model.HttpResponseDTO;
import org.mockserver.templates.engine.TemplateRenderScope;

import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.Assume.assumeThat;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * While {@code controlPlaneNamespaceMapping} is set a JavaScript template has no {@code scenario} binding, by name,
 * by a computed name or by listing the global scope, as scenario state is shared by every namespace, unless it is the
 * template of an expectation with no namespace, an administrator's. A caller bound
 * to namespaces cannot store a JavaScript template at all; this holds for every other template.
 */
public class JavaScriptTemplateNamespaceIsolationTest {

    private static final String BY_NAME = "return { statusCode: 200, body: typeof scenario };";
    private static final String BY_COMPUTED_NAME = "return { statusCode: 200, body: String(typeof globalThis['scen' + 'ario']) };";
    private static final String BY_LISTING = "return { statusCode: 200, body: '[' + Object.getOwnPropertyNames(globalThis).filter(function(name) { return name.indexOf('cenari') >= 0; }).join(',') + ']' };";

    @Before
    public void requiresGraalJs() {
        assumeThat("GraalVM Polyglot API available", JavaScriptTemplateEngine.isPolyglotAvailable(), is(true));
    }

    private static String body(Configuration configuration, String template) {
        return new JavaScriptTemplateEngine(new MockServerLogger(), configuration).executeTemplate(template, request().withPath("/somePath"), HttpResponseDTO.class).getBodyAsString();
    }

    @Test
    public void withoutAMappingTheScenarioHelperIsBound() {
        assertThat(body(configuration(), BY_NAME), is("object"));
        assertThat(body(configuration(), BY_COMPUTED_NAME), is("object"));
        assertThat(body(configuration(), BY_LISTING), is("[scenario]"));
    }

    private static String bodyFor(Configuration configuration, Expectation expectation, String template) {
        Object scope = TemplateRenderScope.enter(configuration, expectation);
        try {
            return body(configuration, template);
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }

    @Test
    public void withAMappingOnlyATemplateOfAnExpectationWithNoNamespaceHasTheScenarioHelper() {
        Configuration mapped = configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
        Expectation administrators = new Expectation(request("/a")).thenRespond(response("a"));
        Expectation namespaced = new Expectation(request("/n")).withNamespace("payments").thenRespond(response("n"));

        assertThat(bodyFor(mapped, administrators, BY_NAME), is("object"));
        assertThat(bodyFor(mapped, administrators, BY_COMPUTED_NAME), is("object"));
        assertThat(bodyFor(mapped, administrators, BY_LISTING), is("[scenario]"));
        for (Expectation notAdministrators : new Expectation[]{namespaced, null}) {
            assertThat(bodyFor(mapped, notAdministrators, BY_NAME), is("undefined"));
            assertThat(bodyFor(mapped, notAdministrators, BY_COMPUTED_NAME), is("undefined"));
            assertThat(bodyFor(mapped, notAdministrators, BY_LISTING), is("[]"));
        }
    }

    @Test
    public void withAMappingTheScenarioHelperIsNotBound() {
        Configuration mapped = configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));

        assertThat(body(mapped, BY_NAME), is("undefined"));
        assertThat(body(mapped, BY_COMPUTED_NAME), is("undefined"));
        assertThat(body(mapped, BY_LISTING), is("[]"));
        assertThat(body(mapped, "return { statusCode: 200, body: typeof faker + ' ' + typeof strings };"), is("object object"));
    }
}
