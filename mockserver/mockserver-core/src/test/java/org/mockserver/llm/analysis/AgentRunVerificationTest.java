package org.mockserver.llm.analysis;

import org.junit.Test;
import org.mockserver.model.Body;
import org.mockserver.model.Provider;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;

/**
 * The request body rules: each malformed request is refused with a message naming the field, never read as a check
 * that asks for less.
 */
public class AgentRunVerificationTest {

    private static final String RUN = "\"run\":{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"run-1\"}";

    private static String refused(String body) {
        return assertThrows(IllegalArgumentException.class, () -> AgentRunVerification.fromJson(body)).getMessage();
    }

    @Test
    public void shouldReadTheDefaults() {
        AgentRunVerification verification = AgentRunVerification.fromJson("{" + RUN + ",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"cancel\",\"maxCalls\":0}]}");

        assertThat(verification.getProvider(), is(nullValue()));
        assertThat(verification.getOrder(), is(AgentRunVerification.Order.IN_ORDER));
        assertThat(verification.getExpectedTools().get(0).getMinCalls(), is(1));
        assertThat(verification.getExpectedTools().get(0).getMaxCalls(), is(nullValue()));
        assertThat(verification.getExpectedTools().get(1).getMinCalls(), is(0));
        assertThat(verification.getRun().getSource(), is(AgentRunSelector.Source.HEADER));
    }

    @Test
    public void shouldReadAProviderCaseInsensitivelyAndAutoAsDetection() {
        assertThat(AgentRunVerification.fromJson("{\"provider\":\"openai\"," + RUN + ",\"maxToolCalls\":1}").getProvider(), is(Provider.OPENAI));
        assertThat(AgentRunVerification.fromJson("{\"provider\":\"AUTO\"," + RUN + ",\"maxToolCalls\":1}").getProvider(), is(nullValue()));
    }

    @Test
    public void shouldRefuseMalformedRequests() {
        assertThat(refused("not json"), containsString("not valid JSON"));
        assertThat(refused("[]"), containsString("JSON object"));
        assertThat(refused("{\"maxToolCalls\":1}"), containsString("$.run is required"));
        assertThat(refused("{" + RUN + "}"), containsString("at least one check is required"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[]}"), containsString("at least one check is required"));
        assertThat(refused("{" + RUN + ",\"maxToolCall\":1}"), containsString("unknown field 'maxToolCall'"));
        assertThat(refused("{\"provider\":\"NOPE\"," + RUN + ",\"maxToolCalls\":1}"), containsString("is not a provider"));
        assertThat(refused("{\"provider\":\"COHERE\"," + RUN + ",\"maxToolCalls\":1}"), containsString("has no chat API"));
        assertThat(refused("{\"order\":\"SOMETIMES\"," + RUN + ",\"maxToolCalls\":1}"), containsString("$.order must be one of"));
        assertThat(refused("{" + RUN + ",\"maxToolCalls\":-1}"), containsString("$.maxToolCalls must be a whole number"));
        assertThat(refused("{" + RUN + ",\"maxToolCalls\":1.5}"), containsString("$.maxToolCalls must be a whole number"));
        assertThat(refused("{" + RUN + ",\"maxCostUsd\":-0.01}"), containsString("$.maxCostUsd must be a number"));
        assertThat(refused("{" + RUN + ",\"maxCostUsd\":\"1\"}"), containsString("$.maxCostUsd must be a number"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"arguments\":{}}]}"), containsString("$.expectedTools[0].name is required"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"count\":1}]}"), containsString("unknown field 'count'"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"minCalls\":3,\"maxCalls\":2}]}"), containsString("maxCalls must be at least minCalls"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"arguments\":\"x\"}]}"), containsString("$.expectedTools[0].arguments must be an object"));
    }

    @Test
    public void shouldRefuseCountsWithStrict() {
        assertThat(refused("{\"order\":\"STRICT\"," + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"maxCalls\":1}]}"), containsString("which STRICT does not take"));
    }

    @Test
    public void shouldRefuseRepeatedEntriesWithAnyOrder() {
        assertThat(refused("{\"order\":\"ANY_ORDER\"," + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"arguments\":{\"x\":1}},{\"name\":\"a\",\"arguments\":{\"x\":1}}]}"),
            containsString("$.expectedTools[1] repeats $.expectedTools[0]"));
        // the same name with different arguments is two checks
        AgentRunVerification.fromJson("{\"order\":\"ANY_ORDER\"," + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"arguments\":{\"x\":1}},{\"name\":\"a\",\"arguments\":{\"x\":2}}]}");
    }

    @Test
    public void shouldCapExpectedTools() {
        StringBuilder tools = new StringBuilder();
        for (int i = 0; i <= AgentRunVerification.MAX_EXPECTED_TOOLS; i++) {
            tools.append(i == 0 ? "" : ",").append("{\"name\":\"t").append(i).append("\"}");
        }
        assertThat(refused("{" + RUN + ",\"expectedTools\":[" + tools + "]}"), containsString("at most 100 are allowed"));
    }

    @Test
    public void shouldReadArgumentMatchers() {
        AgentRunVerification verification = AgentRunVerification.fromJson("{" + RUN + ",\"expectedTools\":["
            + "{\"name\":\"a\",\"arguments\":{\"city\":\"Paris\"}},"
            + "{\"name\":\"b\",\"arguments\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":{\"type\":\"object\"}}},"
            + "{\"name\":\"c\",\"arguments\":{\"type\":\"JSON_PATH\",\"jsonPath\":\"$.city\"}},"
            + "{\"name\":\"d\",\"arguments\":{\"type\":\"REGEX\",\"regex\":\".*Paris.*\"}}]}");

        assertThat(verification.getExpectedTools().get(0).getArgumentsBody().getType(), is(Body.Type.JSON));
        assertThat(verification.getExpectedTools().get(1).getArgumentsBody().getType(), is(Body.Type.JSON_SCHEMA));
        assertThat(verification.getExpectedTools().get(2).getArgumentsBody().getType(), is(Body.Type.JSON_PATH));
        assertThat(verification.getExpectedTools().get(3).getArgumentsBody().getType(), is(Body.Type.REGEX));
    }

    // a matcher that cannot run matches nothing, so maxCalls 0 on it would always pass
    @Test
    public void shouldRefuseArgumentMatchersThatCannotRun() {
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"maxCalls\":0,\"arguments\":{\"type\":\"REGEX\",\"regex\":\"(unclosed\"}}]}"),
            containsString("$.expectedTools[0].arguments is not a valid REGEX body matcher"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"maxCalls\":0,\"arguments\":{\"type\":\"JSON_PATH\",\"jsonPath\":\"$[\"}}]}"),
            containsString("is not a valid JSON_PATH body matcher"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"maxCalls\":0,\"arguments\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":\"not a schema\"}}]}"),
            containsString("is not a valid JSON_SCHEMA body matcher"));
        assertThat(refused("{" + RUN + ",\"expectedTools\":[{\"name\":\"a\",\"maxCalls\":0,\"arguments\":{\"type\":\"JSON\",\"json\":\"{broken\"}}]}"),
            containsString("is not a valid JSON body matcher"));
    }

    @Test
    public void shouldRefuseMalformedRunSelectors() {
        assertThat(refused("{\"run\":{\"source\":\"body\",\"name\":\"x\",\"value\":\"1\"},\"maxToolCalls\":1}"), containsString("$.run.source"));
        assertThat(refused("{\"run\":{\"source\":\"header\",\"name\":\"\",\"value\":\"1\"},\"maxToolCalls\":1}"), containsString("$.run.name"));
        assertThat(refused("{\"run\":{\"source\":\"header\",\"name\":\"x\",\"value\":\"\"},\"maxToolCalls\":1}"), containsString("$.run.value"));
        assertThat(refused("{\"run\":{\"source\":\"header\",\"name\":\"x\",\"value\":\"1\",\"regex\":true},\"maxToolCalls\":1}"), containsString("unknown field 'regex'"));
    }
}
