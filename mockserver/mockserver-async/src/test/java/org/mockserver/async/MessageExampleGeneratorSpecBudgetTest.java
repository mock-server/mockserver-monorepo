package org.mockserver.async;

import org.junit.Test;
import org.mockserver.async.asyncapi.AsyncApiMessage;
import org.mockserver.async.asyncapi.AsyncApiParser;
import org.mockserver.async.asyncapi.AsyncApiSpec;
import org.mockserver.async.controlplane.AsyncApiControlPlaneImpl;
import org.mockserver.async.controlplane.AsyncApiHttpExpectationGenerator;
import org.mockserver.async.publish.MessagePublisher;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

/**
 * The examples built for one spec share a budget, so a spec cannot multiply the per-example limits by its number of
 * channels or messages, and a loaded spec's examples are built once rather than on every publish cycle.
 */
public class MessageExampleGeneratorSpecBudgetTest {

    // each example is just under the per-example character limit
    private static final String NEAR_LIMIT_SCHEMA = "{\"type\":\"array\",\"minItems\":1000,\"maxItems\":1000,"
        + "\"items\":{\"type\":\"string\",\"minLength\":990}}";

    private static String specWithChannels(int channels) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"2.6.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{");
        for (int i = 0; i < channels; i++) {
            spec.append(i > 0 ? "," : "").append("\"c").append(i)
                .append("\":{\"subscribe\":{\"message\":{\"payload\":{\"$ref\":\"#/components/schemas/Big\"}}}}");
        }
        return spec.append("},\"components\":{\"schemas\":{\"Big\":").append(NEAR_LIMIT_SCHEMA).append("}}}").toString();
    }

    // enough channels that their examples together pass the spec-wide character limit
    private static final int TOO_MANY = (int) (MessageExampleGenerator.MAX_SPEC_SYNTHESIZED_CHARACTERS / 990_000) + 1;

    @Test(timeout = 60_000)
    public void shouldAcceptEachExampleOnItsOwn() throws Exception {
        AsyncApiSpec spec = new AsyncApiParser().parse(specWithChannels(1));
        assertThat(new MessageExampleGenerator().generateExample(spec.getChannels().get(0)).length(), greaterThan(990_000));
    }

    @Test(timeout = 60_000)
    public void shouldRefuseExamplesThatTogetherPassTheSpecLimit() throws Exception {
        AsyncApiSpec spec = new AsyncApiParser().parse(specWithChannels(TOO_MANY));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> new MessageExampleGenerator().generateMessageExamples(spec));
        assertThat(e.getMessage(), containsString("MessageExampleGenerator.MAX_SPEC_SYNTHESIZED_CHARACTERS"));
    }

    @Test(timeout = 60_000)
    public void shouldRefuseHttpExpectationsThatTogetherPassTheSpecLimit() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> new AsyncApiHttpExpectationGenerator().generate(specWithChannels(TOO_MANY)));
        assertThat(e.getMessage(), containsString("MAX_SPEC_SYNTHESIZED_CHARACTERS"));
    }

    @Test(timeout = 60_000)
    public void shouldRefuseALoadWhoseExamplesTogetherPassTheSpecLimit() {
        AsyncApiControlPlaneImpl controlPlane = new AsyncApiControlPlaneImpl();
        try {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> controlPlane.load(specWithChannels(TOO_MANY)));
            assertThat(e.getMessage(), containsString("MAX_SPEC_SYNTHESIZED_CHARACTERS"));
        } finally {
            controlPlane.reset();
        }
    }

    @Test
    public void shouldBuildEachExampleOnceAndReuseItEveryPublishCycle() throws Exception {
        AsyncApiSpec spec = new AsyncApiParser().parse("asyncapi: 3.0.0\n"
            + "info: { title: Reuse, version: 1.0.0 }\n"
            + "channels:\n"
            + "  orders:\n"
            + "    messages:\n"
            + "      created: { payload: { type: object, properties: { id: { type: string } } } }\n"
            + "      cancelled: { payload: { type: object, properties: { reason: { type: string } } } }\n");
        AtomicInteger built = new AtomicInteger();
        MessageExampleGenerator counting = new MessageExampleGenerator() {
            @Override
            public String generateExample(AsyncApiMessage message, Budget budget) {
                built.incrementAndGet();
                return super.generateExample(message, budget);
            }
        };
        List<String> published = new ArrayList<>();
        MessagePublisher publisher = new MessagePublisher() {
            @Override
            public void publish(String channel, String payload) {
                published.add(payload);
            }

            @Override
            public void close() {
            }
        };

        AsyncApiMockOrchestrator orchestrator = new AsyncApiMockOrchestrator(spec, publisher, counting);
        for (int cycle = 0; cycle < 3; cycle++) {
            orchestrator.publishAll();
        }

        assertThat(built.get(), is(2));
        assertThat(published, hasSize(6));
        assertThat(published.subList(0, 2), is(published.subList(4, 6)));
    }
}
