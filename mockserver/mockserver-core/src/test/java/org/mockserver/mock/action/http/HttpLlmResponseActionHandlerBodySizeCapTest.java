package org.mockserver.mock.action.http;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.ProviderCodec;
import org.mockserver.llm.codec.OpenAiChatCompletionsCodec;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Completion;
import org.mockserver.model.HttpRequest;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.CompletionGeneration.generation;
import static org.mockserver.model.LogNormal.logNormal;

/**
 * The response action decodes the request (to count prompt tokens) only when its body is within
 * {@code maxLlmConversationBodySize}, the same cap the conversation matcher applies. Uses the
 * {@link Configuration} instance only, so it runs in the parallel phase.
 */
public class HttpLlmResponseActionHandlerBodySizeCapTest {

    private static final int CAP = 16_384;

    private final Configuration configuration = Configuration.configuration()
        .maxLlmConversationBodySize(CAP)
        .llmInferUsageEnabled(true);
    private final HttpLlmResponseActionHandler handler = new HttpLlmResponseActionHandler(new MockServerLogger(), configuration);

    private static HttpRequest chatRequest(int contentLength) {
        return HttpRequest.request().withPath("/v1/chat/completions")
            .withBody("{\"messages\":[{\"role\":\"user\",\"content\":\"" + "x ".repeat(contentLength / 2) + "\"}]}");
    }

    private static Completion generating() {
        return completion().withGenerate(generation().withOutputTokens(logNormal().withMedian(4.0).withSigma(0.0)).withSeed(1L));
    }

    @Test
    public void shouldNotDecodeAnOversizedBodyToGenerateACompletion() {
        ProviderCodec codec = spy(new OpenAiChatCompletionsCodec());

        Completion generated = handler.withGeneratedCompletionIfConfigured(generating(), codec, chatRequest(CAP + 1_000));

        verify(codec, never()).decode(any());
        assertThat("an oversized prompt counts as no input tokens", generated.getUsage().getInputTokens(), is(0));
    }

    @Test
    public void shouldDecodeABodyWithinTheCapToGenerateACompletion() {
        ProviderCodec codec = spy(new OpenAiChatCompletionsCodec());

        Completion generated = handler.withGeneratedCompletionIfConfigured(generating(), codec, chatRequest(CAP - 1_000));

        verify(codec, times(1)).decode(any());
        assertThat(generated.getUsage().getInputTokens(), greaterThan(0));
    }

    @Test
    public void shouldNotDecodeAnOversizedBodyToInferUsage() {
        ProviderCodec codec = spy(new OpenAiChatCompletionsCodec());

        Completion inferred = handler.withInferredUsageIfEnabled(completion().withText("a reply"), codec, chatRequest(CAP + 1_000));

        verify(codec, never()).decode(any());
        assertThat(inferred.getUsage(), is(notNullValue()));
        assertThat(inferred.getUsage().getInputTokens(), is(0));
    }

    @Test
    public void shouldDecodeABodyWithinTheCapToInferUsage() {
        ProviderCodec codec = spy(new OpenAiChatCompletionsCodec());

        Completion inferred = handler.withInferredUsageIfEnabled(completion().withText("a reply"), codec, chatRequest(CAP - 1_000));

        verify(codec, times(1)).decode(any());
        assertThat(inferred.getUsage().getInputTokens(), greaterThan(0));
    }
}
