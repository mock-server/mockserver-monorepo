package org.mockserver.mock;

import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.model.Action;
import org.mockserver.validator.SchemaProblem;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Refuses, before any is saved, an expectation with several actions and not exactly one marked {@code "primary": true},
 * which could never be served.
 */
public final class ExpectationActionCheck {

    private static final int MAX_REPORTED = 25;

    private ExpectationActionCheck() {
    }

    /**
     * @throws MockServerErrorException when any of {@code expectations} has several actions without exactly one primary
     */
    public static void checkAll(Expectation... expectations) {
        List<SchemaProblem> problems = new ArrayList<>();
        int refused = 0;
        for (int i = 0; i < expectations.length; i++) {
            Expectation expectation = expectations[i];
            if (expectation == null || resolves(expectation)) {
                continue;
            }
            if (++refused <= MAX_REPORTED) {
                String location = expectations.length > 1 ? "$[" + i + "]" : "$";
                problems.add(SchemaProblem.problem(SchemaProblem.Kind.OTHER, describe(actions(expectation)))
                    .location(location)
                    .pointer(expectations.length > 1 ? "/" + i : "")
                    .hint("keep one action, or mark exactly one with \"primary\": true")
                    .build());
            }
        }
        if (refused > 0) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format")
                .problems(problems)
                .problemsNotShown(refused - problems.size())
                .build());
        }
    }

    // the serving path's own resolution is the test, so only an expectation it would refuse is refused here
    private static boolean resolves(Expectation expectation) {
        try {
            expectation.getAction();
            return true;
        } catch (IllegalArgumentException multipleActions) {
            return false;
        }
    }

    private static String describe(Map<String, Action<?>> actions) {
        List<String> primary = new ArrayList<>();
        for (Map.Entry<String, Action<?>> action : actions.entrySet()) {
            if (action.getValue().isPrimary()) {
                primary.add(action.getKey());
            }
        }
        return primary.size() > 1
            ? "the expectation marks " + primary.size() + " actions \"primary\": true, " + names(primary)
            : "the expectation has " + actions.size() + " actions, " + names(new ArrayList<>(actions.keySet())) + ", and none is marked \"primary\": true";
    }

    private static String names(List<String> names) {
        if (names.size() <= 1) {
            return String.join("", names);
        }
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
    }

    // each action by its JSON field name, in the order the expectation format lists them
    private static Map<String, Action<?>> actions(Expectation expectation) {
        Map<String, Action<?>> actions = new LinkedHashMap<>();
        if (expectation.getHttpResponses() == null || expectation.getHttpResponses().isEmpty()) {
            put(actions, "httpResponse", expectation.getHttpResponse());
        }
        put(actions, "httpResponseTemplate", expectation.getHttpResponseTemplate());
        put(actions, "httpResponseClassCallback", expectation.getHttpResponseClassCallback());
        put(actions, "httpResponseObjectCallback", expectation.getHttpResponseObjectCallback());
        put(actions, "httpForward", expectation.getHttpForward());
        put(actions, "httpForwardTemplate", expectation.getHttpForwardTemplate());
        put(actions, "httpForwardClassCallback", expectation.getHttpForwardClassCallback());
        put(actions, "httpForwardObjectCallback", expectation.getHttpForwardObjectCallback());
        put(actions, "httpOverrideForwardedRequest", expectation.getHttpOverrideForwardedRequest());
        put(actions, "httpForwardValidateAction", expectation.getHttpForwardValidateAction());
        put(actions, "httpForwardWithFallback", expectation.getHttpForwardWithFallback());
        put(actions, "httpSseResponse", expectation.getHttpSseResponse());
        put(actions, "httpLlmResponse", expectation.getHttpLlmResponse());
        put(actions, "httpWebSocketResponse", expectation.getHttpWebSocketResponse());
        put(actions, "grpcStreamResponse", expectation.getGrpcStreamResponse());
        put(actions, "grpcBidiResponse", expectation.getGrpcBidiResponse());
        put(actions, "binaryResponse", expectation.getBinaryResponse());
        put(actions, "dnsResponse", expectation.getDnsResponse());
        put(actions, "httpError", expectation.getHttpError());
        return actions;
    }

    private static void put(Map<String, Action<?>> actions, String name, Action<?> action) {
        if (action != null) {
            actions.put(name, action);
        }
    }
}
