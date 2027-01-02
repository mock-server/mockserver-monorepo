package org.mockserver.serialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatcherBuilder;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;

/**
 * Each matcher shape with a value that has nothing to match on, such as {@code {"not": true}}, beside what 9.4.1 did
 * with it: the PUT status, and for each probe request 200 (matched), 404 (not matched) or 500. The 9.4.1 column was
 * recorded against the released 9.4.1 jar. A shape is refused only if no request matched it on 9.4.1; a request 9.4.1
 * matched or did not match is matched or not matched the same way; a request 9.4.1 answered with a 500 now gets an
 * answer, and the table says why for every shape whose outcome differs.
 */
public class ValuelessMatcherShapesTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final MockServerLogger mockServerLogger = new MockServerLogger(ValuelessMatcherShapesTest.class);
    private final ExpectationSerializer serializer = new ExpectationSerializer(mockServerLogger);

    @Test
    public void shouldMatchTheRequestsThat941MatchedAndRefuseOnlyWhatNoRequestCouldMatch() throws Exception {
        JsonNode table = OBJECT_MAPPER.readTree(FileReader.readFileFromClassPathOrPath("org/mockserver/serialization/valueless-matcher-shapes.json"));
        List<String> problems = new ArrayList<>();
        for (JsonNode shape : table.get("shapes")) {
            String id = shape.get("id").asText();
            JsonNode v941 = shape.get("v941");
            JsonNode expected = shape.get("ours");
            ObjectNode actual = outcome(shape, table.get("probes"));
            if (!actual.equals(expected)) {
                problems.add(id + " expected " + expected + " but was " + actual);
            }
            if (!actual.equals(v941) && shape.path("why").asText().isEmpty()) {
                problems.add(id + " differs from 9.4.1 without a reason");
            }
            boolean refused = actual.get("put").asInt() == 400;
            for (String probe : iterable(v941.get("probes"))) {
                int then = v941.get("probes").get(probe).asInt();
                if (refused && then == 200) {
                    problems.add(id + " is refused, but 9.4.1 matched " + probe);
                }
                if (!refused && then != 500 && actual.get("probes").get(probe).asInt() != then) {
                    problems.add(id + " answers " + probe + " differently from 9.4.1");
                }
                if (!refused && actual.get("probes").get(probe).asInt() == 500) {
                    problems.add(id + " still gives a 500 for " + probe);
                }
            }
        }
        assertThat(String.join("\n", problems), problems, is(empty()));
    }

    ObjectNode outcome(JsonNode shape, JsonNode probes) {
        ObjectNode expectationJson = OBJECT_MAPPER.createObjectNode();
        expectationJson.set("httpRequest", shape.get("httpRequest"));
        JsonNode httpResponse = shape.get("httpResponse");
        expectationJson.set("httpResponse", httpResponse == null || httpResponse.isNull() ? OBJECT_MAPPER.createObjectNode().put("body", "hit") : httpResponse);
        ObjectNode outcome = OBJECT_MAPPER.createObjectNode();
        ObjectNode probeOutcomes = OBJECT_MAPPER.createObjectNode();
        Expectation expectation;
        try {
            expectation = serializer.deserialize(expectationJson.toString());
            outcome.put("put", 201);
        } catch (IllegalArgumentException refused) {
            expectation = null;
            outcome.put("put", 400);
        }
        // what a retrieve, a persisted file or another cluster node reads back must match the same requests
        Expectation reloaded = expectation != null ? serializer.deserialize(serializer.serialize(expectation)) : null;
        for (JsonNode probeId : shape.get("probes")) {
            HttpRequest probe = probe(probes.get(probeId.asText()));
            probeOutcomes.put(probeId.asText(), expectation == null ? 400 : status(expectation, reloaded, probe));
        }
        outcome.set("probes", probeOutcomes);
        return outcome;
    }

    private int status(Expectation expectation, Expectation reloaded, HttpRequest probe) {
        try {
            boolean matched = new MatcherBuilder(Configuration.configuration(), mockServerLogger).transformsToMatcher(expectation).matches(null, probe);
            boolean reloadedMatched = new MatcherBuilder(Configuration.configuration(), mockServerLogger).transformsToMatcher(reloaded).matches(null, probe);
            return matched != reloadedMatched ? 409 : matched ? 200 : 404;
        } catch (RuntimeException failed) {
            return 500;
        }
    }

    private static HttpRequest probe(JsonNode probe) {
        HttpRequest request = request()
            .withMethod(probe.path("method").asText("GET"))
            .withPath(probe.path("path").asText("/a"))
            .withHeader("Host", "localhost")
            .withHeader("User-Agent", "probe");
        for (Map.Entry<String, List<String>> query : grouped(probe.get("query")).entrySet()) {
            request.withQueryStringParameter(query.getKey(), query.getValue().toArray(new String[0]));
        }
        for (Map.Entry<String, List<String>> header : grouped(probe.get("headers")).entrySet()) {
            request.withHeader(header.getKey(), header.getValue().toArray(new String[0]));
        }
        List<String> cookieHeader = new ArrayList<>();
        for (Map.Entry<String, List<String>> cookie : grouped(probe.get("cookies")).entrySet()) {
            request.withCookie(cookie.getKey(), cookie.getValue().get(0));
            cookieHeader.add(cookie.getKey() + "=" + cookie.getValue().get(0));
        }
        if (!cookieHeader.isEmpty()) {
            request.withHeader("Cookie", String.join("; ", cookieHeader));
        }
        List<String> form = new ArrayList<>();
        for (Map.Entry<String, List<String>> parameter : grouped(probe.get("form")).entrySet()) {
            for (String value : parameter.getValue()) {
                form.add(parameter.getKey() + "=" + value);
            }
        }
        if (!form.isEmpty()) {
            request.withHeader("Content-Type", "application/x-www-form-urlencoded").withBody(String.join("&", form));
        }
        return request;
    }

    private static Map<String, List<String>> grouped(JsonNode pairs) {
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        if (pairs != null) {
            for (JsonNode pair : pairs) {
                grouped.computeIfAbsent(pair.get(0).asText(), name -> new ArrayList<>()).add(pair.get(1).asText());
            }
        }
        return grouped;
    }

    private static Iterable<String> iterable(JsonNode object) {
        return object::fieldNames;
    }
}
