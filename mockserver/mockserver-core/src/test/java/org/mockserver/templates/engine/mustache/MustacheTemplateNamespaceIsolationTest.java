package org.mockserver.templates.engine.mustache;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.templates.engine.TemplateRenderScope;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * jmustache reads any field or zero-argument method of what a template holds, and a map's entries, values and keys.
 * While {@code controlPlaneNamespaceMapping} is set no Mustache template reaches the scenario state every namespace
 * shares, however it gets there, nor any object outside the template types: the server state, its configuration or a
 * helper's internals. Without a mapping the engine is as before.
 * <p>
 * An unset scenario reads as {@code Started}, so a render that holds {@code Started} has reached the scenario helper.
 * A template of an expectation with no namespace, an administrator's, keeps the scenario helper but not the server.
 */
public class MustacheTemplateNamespaceIsolationTest {

    private static final String SCENARIO_BY_VALUES = "{{#values}}{{#get}}checkout-flow{{/get}}{{/values}}";
    private static final String SCENARIO_BY_ENTRY_SET = "{{#entrySet}}{{key}}:{{#value.get}}checkout-flow{{/value.get}};{{/entrySet}}";
    private static final String KEY_SET = "{{#keySet}}{{.}},{{/keySet}}";

    private final HttpRequest request = request().withPath("/somePath").withHeader("x-team", "a").withBody("{\"a\":\"json-value\"}");

    private static Configuration mapped() {
        return configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments"), "scope:team-b", Set.of("search")));
    }

    private static MustacheTemplateEngine engine(Configuration configuration) {
        return new MustacheTemplateEngine(new MockServerLogger(configuration, MustacheTemplateNamespaceIsolationTest.class), configuration);
    }

    private String renderOrFailure(MustacheTemplateEngine engine, String template) {
        try {
            return engine.renderTemplate(template, request);
        } catch (RuntimeException failure) {
            StringBuilder messages = new StringBuilder("FAILED ");
            for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
                messages.append(cause).append('\n');
            }
            return messages.toString();
        }
    }

    // ---- the scenario helper, by name or by iterating the root ----

    @Test
    public void withoutAMappingEveryFormReachesTheScenarioHelper() {
        MustacheTemplateEngine engine = engine(configuration());

        assertThat(engine.renderTemplate("{{#scenario.get}}checkout-flow{{/scenario.get}}", request), is("Started"));
        assertThat(engine.renderTemplate(SCENARIO_BY_VALUES, request), containsString("Started"));
        assertThat(engine.renderTemplate(SCENARIO_BY_ENTRY_SET, request), containsString("scenario:Started;"));
        assertThat(engine.renderTemplate(KEY_SET, request), containsString("scenario,"));
    }

    @Test
    public void withAMappingNoFormReachesTheScenarioHelper() {
        MustacheTemplateEngine engine = engine(mapped());

        for (String template : List.of("{{#scenario.get}}checkout-flow{{/scenario.get}}", SCENARIO_BY_VALUES, SCENARIO_BY_ENTRY_SET, KEY_SET,
            "{{#entrySet}}{{#value.values}}{{#get}}checkout-flow{{/get}}{{/value.values}}{{/entrySet}}")) {
            String rendered = renderOrFailure(engine, template);
            assertThat(template, rendered, not(containsString("Started")));
            assertThat(template, rendered, not(containsString("scenario")));
        }
    }

    private String renderFor(MustacheTemplateEngine engine, Configuration configuration, Expectation expectation, String template) {
        Object scope = TemplateRenderScope.enter(configuration, expectation);
        try {
            return renderOrFailure(engine, template);
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }

    @Test
    public void withAMappingOnlyATemplateOfAnExpectationWithNoNamespaceReachesTheScenarioHelper() {
        Configuration configuration = mapped();
        MustacheTemplateEngine engine = engine(configuration);
        Expectation administrators = new Expectation(request("/a")).thenRespond(response("a"));
        Expectation namespaced = new Expectation(request("/n")).withNamespace("payments").thenRespond(response("n"));

        assertThat(renderFor(engine, configuration, administrators, "{{#scenario.get}}checkout-flow{{/scenario.get}}"), is("Started"));
        assertThat(renderFor(engine, configuration, administrators, SCENARIO_BY_VALUES), containsString("Started"));
        assertThat(renderFor(engine, configuration, administrators, SCENARIO_BY_ENTRY_SET), containsString("scenario:Started;"));
        assertThat(renderFor(engine, configuration, administrators, KEY_SET), containsString("scenario,"));

        for (Expectation notAdministrators : new Expectation[]{namespaced, null}) {
            for (String template : List.of("{{#scenario.get}}checkout-flow{{/scenario.get}}", SCENARIO_BY_VALUES, SCENARIO_BY_ENTRY_SET, KEY_SET,
                "{{#entrySet}}{{#value.values}}{{#get}}checkout-flow{{/get}}{{/value.values}}{{/entrySet}}")) {
                String rendered = renderFor(engine, configuration, notAdministrators, template);
                assertThat(template, rendered, not(containsString("Started")));
                assertThat(template, rendered, not(containsString("scenario")));
            }
        }
    }

    @Test
    public void withAMappingATemplateOfAnExpectationWithNoNamespaceIsStillKeptToTheTemplateTypes() {
        Configuration configuration = mapped().maxExpectations(4321);
        Expectation administrators = new Expectation(request("/a")).thenRespond(response("a"));

        String rendered = renderFor(engine(configuration), configuration, administrators, "{{request.mockServerLogger.configuration.maxExpectations}}");

        assertThat(rendered, not(containsString("4321")));
        assertThat(rendered, containsString("is not available to templates while controlPlaneNamespaceMapping is set"));
    }

    @Test
    public void theEngineFollowsTheMappingWhenItChanges() {
        Configuration configuration = configuration();
        MustacheTemplateEngine engine = engine(configuration);
        assertThat(engine.renderTemplate(SCENARIO_BY_VALUES, request), containsString("Started"));

        configuration.controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
        assertThat(renderOrFailure(engine, SCENARIO_BY_VALUES), not(containsString("Started")));

        configuration.controlPlaneNamespaceMapping(Map.of());
        assertThat(engine.renderTemplate(SCENARIO_BY_VALUES, request), containsString("Started"));
    }

    // ---- fields, static fields and lambdas: the server state and configuration ----

    @Test
    public void withoutAMappingATemplateReachesTheServerThroughTheRequestsFields() {
        // the reason for the closed set of types: from the request's logger to the configuration and, in a server, its state
        assertThat(engine(configuration().maxExpectations(4321)).renderTemplate("{{request.mockServerLogger.configuration.maxExpectations}}", request), is("4321"));
    }

    @Test
    public void withAMappingNoObjectOutsideTheTemplateTypesIsReached() {
        MustacheTemplateEngine engine = engine(mapped().maxExpectations(4321));

        for (String template : List.of(
            "{{request.mockServerLogger.configuration.maxExpectations}}",
            "{{request.mockServerLogger}}",
            "{{request.source}}",
            "{{now.BUILT_IN_HELPERS.scenario}}",
            "{{#now.BUILT_IN_HELPERS.values}}{{.}}{{/now.BUILT_IN_HELPERS.values}}",
            "{{jwt.asymmetricKeyPair}}",
            "{{jsonTransform.objectMapper}}",
            "{{faker.fakeValuesService}}",
            "{{faker.context}}")) {
            String rendered = renderOrFailure(engine, template);
            assertThat(template, rendered, containsString("is not available to templates while controlPlaneNamespaceMapping is set"));
            assertThat(template, rendered, not(containsString("4321")));
        }
    }

    @Test
    public void withAMappingALambdaIsRunButNothingIsFoundOnIt() {
        // a lambda's fields hold what it captured, such as the engine
        String template = "[{{xPath.arg$1}}][{{xPath.arg$1.configuration.maxExpectations}}]";
        assertThat(engine(configuration().maxExpectations(4321)).renderTemplate(template, request), containsString("4321"));
        assertThat(renderOrFailure(engine(mapped().maxExpectations(4321)), template), is("[][]"));
    }

    // ---- templates that keep to the template types render as before ----

    @Test
    public void withAMappingTemplatesThatKeepToTheTemplateTypesRenderAsWithout() {
        for (String template : List.of(
            "{{request.path}} {{request.method}} {{request.body}}",
            "{{#request.headers.entrySet}}{{key}}={{#value}}{{.}}{{/value}};{{/request.headers.entrySet}}",
            "{{#request.headers.x-team}}{{.}}{{/request.headers.x-team}}",
            "{{#jsonPath}}$.a{{/jsonPath}}{{#jsonPathResult}}{{.}}{{/jsonPathResult}}",
            "{{#lists.range.1.3}}{{.}},{{/lists.range.1.3}}",
            "{{#systemValue.env}}NOT_ALLOWED{{/systemValue.env}}",
            "{{#request.path}}{{request.path.length}}{{/request.path}}")) {
            assertThat(template, engine(mapped()).renderTemplate(template, request), is(engine(configuration()).renderTemplate(template, request)));
        }
        assertThat(engine(mapped()).renderTemplate("{{faker.name.firstName}}", request).isEmpty(), is(false));
        assertThat(engine(mapped()).renderTemplate("{{now_epoch}}", request).isEmpty(), is(false));
    }
}
