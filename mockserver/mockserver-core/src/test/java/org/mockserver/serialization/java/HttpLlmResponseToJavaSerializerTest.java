package org.mockserver.serialization.java;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.CompletionGeneration.generation;
import static org.mockserver.model.HttpLlmResponse.llmResponse;
import static org.mockserver.model.LogNormal.logNormal;
import static org.mockserver.model.Ttft.ttft;

public class HttpLlmResponseToJavaSerializerTest {

    @Test
    public void shouldSerializeCompletionGenerate() {
        String java = new HttpLlmResponseToJavaSerializer().serialize(0, llmResponse()
            .withCompletion(completion()
                .withGenerate(generation()
                    .withOutputTokens(logNormal().withMedian(250.0).withSigma(0.8).withMin(16.0))
                    .withTokensPerSecond(logNormal().withMedian(60.0))
                    .withTtft(ttft().withBaseMs(120.0).withMsPerKiloInputTokens(85.0).withJitter(0.25))
                    .withSeed(42L))));

        String compact = java.replaceAll("\\s+", "");
        assertThat(compact, containsString(".withGenerate(CompletionGeneration.generation()"));
        assertThat(compact, containsString(".withOutputTokens(LogNormal.logNormal().withMedian(250.0).withSigma(0.8).withMin(16.0))"));
        assertThat(compact, containsString(".withTokensPerSecond(LogNormal.logNormal().withMedian(60.0))"));
        assertThat(compact, containsString(".withTtft(Ttft.ttft().withBaseMs(120.0).withMsPerKiloInputTokens(85.0).withJitter(0.25))"));
        assertThat(compact, containsString(".withSeed(42L)"));
    }
}
