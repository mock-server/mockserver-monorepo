package org.mockserver.mock;

/**
 * Finds the fields of an expectation that read or change scenario state. {@link ScenarioManager} is not keyed by
 * namespace, so a caller bound to namespaces that could use them would read or overwrite every other namespace's
 * scenario states and captured values.
 * <p>
 * Templates are not checked here. While a namespace mapping is set no template engine binds the {@code scenario}
 * helper, and Mustache keeps templates to a closed set of types, so no template text reaches scenario state, however
 * it names it.
 */
final class SharedScenarioStateUse {

    private SharedScenarioStateUse() {
    }

    /**
     * @return what uses scenario state, for the refusal, or null when nothing does
     */
    static String of(Expectation expectation) {
        if (expectation.getScenarioName() != null || expectation.getScenarioState() != null || expectation.getNewScenarioState() != null) {
            return "scenarioName, scenarioState or newScenarioState";
        }
        if (expectation.getCapture() != null && !expectation.getCapture().isEmpty()) {
            return "capture";
        }
        if (expectation.getCrossProtocolScenarios() != null && !expectation.getCrossProtocolScenarios().isEmpty()) {
            return "crossProtocolScenarios";
        }
        return null;
    }
}
