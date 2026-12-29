package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.model.CaptureRule;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * What in an expectation reads or changes the scenario state every namespace shares. Pure functions of their input.
 */
public class SharedScenarioStateUseTest {

    private static String of(Expectation expectation) {
        return SharedScenarioStateUse.of(expectation);
    }

    private static Expectation plain() {
        return new Expectation(request("/a")).withId("a").thenRespond(response("body"));
    }

    @Test
    public void aPlainExpectationUsesNone() {
        assertThat(of(plain()), nullValue());
    }

    @Test
    public void findsTheScenarioFieldsAndCapture() {
        assertThat(of(plain().withScenarioName("flow")), containsString("scenarioName"));
        assertThat(of(plain().withNewScenarioState("done")), containsString("newScenarioState"));
        assertThat(of(plain().withCapture(CaptureRule.capture(CaptureRule.Source.header, "X-Token", "token"))), is("capture"));
    }

    @Test
    public void templateTextIsLeftToTheEnginesWhichBindNoScenarioHelperWhileAMappingIsSet() {
        assertThat(of(new Expectation(request("/a")).withId("a").thenRespond(response("{{#scenario.get}}token{{/scenario.get}}"))), nullValue());
        assertThat(of(new Expectation(request("/a")).withId("a").thenRespond(response("a scenario"))), nullValue());
    }

    @Test
    public void findsCrossProtocolScenarios() {
        assertThat(of(plain().withCrossProtocolScenarios(java.util.List.of(org.mockserver.model.CrossProtocolScenario.onHttpPath("/a", "flow", "done")))), is("crossProtocolScenarios"));
    }
}
