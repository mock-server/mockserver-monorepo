package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * A match failure that quotes a request value holding one of the request's credentials masks it before escaping it,
 * when {@code redactSecretsInLog} is on.
 */
public class SchemaFailureCredentialMaskingTest {

    private static final String CREDENTIAL = "s3cr\u0085et-\u202ev\"alue-4711";

    private static String differences(MockServerLogger logger, BodyMatcher<String> matcher, String body) {
        HttpRequest request = request("/a").withHeader("Authorization", CREDENTIAL).withBody(body);
        MatchDifference context = new MatchDifference(true, request);
        context.currentField(MatchDifference.Field.BODY);
        assertThat(matcher.matches(context, body), is(false));
        StringBuilder text = new StringBuilder();
        for (List<String> field : context.getAllDifferences().values()) {
            text.append(String.join("\n", field));
        }
        return text.toString();
    }

    @Test
    public void shouldMaskAFoundCredentialInEachSchemaMatchFailure() {
        MockServerLogger redacting = new MockServerLogger(configuration().redactSecretsInLog(true), SchemaFailureCredentialMaskingTest.class);
        String quoted = CREDENTIAL.replace("\"", "\\\"");
        String numberSchema = "{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"number\"}}}";

        String[] failures = {
            differences(redacting, new JsonSchemaMatcher(redacting, numberSchema), "{\"note\":\"" + quoted + "\"}"),
            differences(redacting, new GraphQLMatcher(redacting, "query Q { a }", null, numberSchema),
                "{\"query\":\"query Q { a }\",\"variables\":{\"note\":\"" + quoted + "\"}}"),
            differences(redacting, new JsonRpcMatcher(redacting, "m", numberSchema), "{\"jsonrpc\":\"2.0\",\"method\":\"m\",\"params\":{\"note\":\"" + quoted + "\"},\"id\":1}")
        };
        // the difference also quotes the raw body, which the log's scrub masks as the raw credential it is
        for (String failure : failures) {
            assertThat(failure, containsString("found a redacted value"));
            assertThat(failure, not(containsString("found \"s3cr")));
        }
        MockServerLogger showing = new MockServerLogger(configuration().redactSecretsInLog(false), SchemaFailureCredentialMaskingTest.class);
        assertThat("redaction off shows it", differences(showing, new JsonSchemaMatcher(showing, numberSchema), "{\"note\":\"" + quoted + "\"}"), containsString("found \"s3cr"));
    }
}
