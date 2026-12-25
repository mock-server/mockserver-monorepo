package org.mockserver.llm.client;

import org.junit.Test;
import org.mockserver.llm.ParsedConversation;
import org.mockserver.llm.ParsedMessage;
import org.mockserver.model.Completion;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.Provider;

import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.mockserver.model.HttpResponse.response;

public class LlmCompletionServiceTest {

    private static ParsedConversation prompt() {
        return ParsedConversation.of(Collections.singletonList(
            new ParsedMessage(ParsedMessage.Role.USER, "hello", null, null)));
    }

    private static LlmBackend ollama() {
        return LlmBackend.of(Provider.OLLAMA, null);
    }

    @Test
    public void returnsCompletionOnSuccess() {
        LlmTransport transport = (request, timeout) -> response().withStatusCode(200)
            .withBody("{\"message\":{\"content\":\"hi there\"}}");
        Optional<Completion> result = new LlmCompletionService(transport).complete(ollama(), prompt());
        assertThat(result.isPresent(), is(true));
        assertThat(result.get().getText(), is("hi there"));
    }

    @Test
    public void failsClosedOnTransportException() {
        LlmTransport transport = (request, timeout) -> {
            throw new RuntimeException("connection refused");
        };
        assertThat(new LlmCompletionService(transport).complete(ollama(), prompt()).isPresent(), is(false));
    }

    @Test
    public void failsClosedOnNon2xx() {
        LlmTransport transport = (request, timeout) -> response().withStatusCode(429).withBody("rate limited");
        assertThat(new LlmCompletionService(transport).complete(ollama(), prompt()).isPresent(), is(false));
    }

    @Test
    public void failsClosedOn3xxRedirect() {
        LlmTransport transport = (request, timeout) -> response().withStatusCode(302).withBody("");
        assertThat(new LlmCompletionService(transport).complete(ollama(), prompt()).isPresent(), is(false));
    }

    @Test
    public void failsClosedOnNullResponse() {
        LlmTransport transport = (request, timeout) -> null;
        assertThat(new LlmCompletionService(transport).complete(ollama(), prompt()).isPresent(), is(false));
    }

    @Test
    public void returnsEmptyWhenNoClientRegisteredForProvider() {
        // an empty registry (the static block only populates the singleton)
        LlmClientRegistry emptyRegistry = new LlmClientRegistry();
        LlmTransport transport = (request, timeout) -> response().withStatusCode(200).withBody("{}");
        Optional<Completion> result = new LlmCompletionService(transport, emptyRegistry).complete(ollama(), prompt());
        assertThat(result.isPresent(), is(false));
    }

    @Test
    public void cachesResponseByPromptWithinRun() {
        AtomicInteger calls = new AtomicInteger();
        LlmTransport transport = (request, timeout) -> {
            calls.incrementAndGet();
            return response().withStatusCode(200).withBody("{\"message\":{\"content\":\"cached\"}}");
        };
        LlmCompletionService service = new LlmCompletionService(transport);
        service.complete(ollama(), prompt());
        service.complete(ollama(), prompt());
        assertThat(calls.get(), is(1));
    }

    private static ParsedConversation prompt(String text) {
        return ParsedConversation.of(Collections.singletonList(
            new ParsedMessage(ParsedMessage.Role.USER, text, null, null)));
    }

    private static String repeat(char c, int times) {
        char[] chars = new char[times];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    @Test
    public void cacheIsBoundedByTheBytesOfTheCompletionsItHolds() {
        AtomicInteger calls = new AtomicInteger();
        String largeAnswer = repeat('a', 1024 * 1024);
        LlmTransport transport = (request, timeout) -> {
            calls.incrementAndGet();
            return response().withStatusCode(200).withBody("{\"message\":{\"content\":\"" + largeAnswer + "\"}}");
        };
        LlmCompletionService service = new LlmCompletionService(transport);
        int prompts = (int) (2 * LlmCompletionService.MAX_CACHE_BYTES / largeAnswer.length());

        for (int i = 0; i < prompts; i++) {
            service.complete(ollama(), prompt("question " + i));
        }
        assertThat(service.cachedBytes() <= LlmCompletionService.MAX_CACHE_BYTES, is(true));

        service.complete(ollama(), prompt("question 0"));
        assertThat(calls.get(), is(prompts + 1));
        service.complete(ollama(), prompt("question " + (prompts - 1)));
        assertThat(calls.get(), is(prompts + 1));
    }

    @Test
    public void cacheIsBoundedByTheBytesOfThePromptsItIsKeyedBy() {
        AtomicInteger calls = new AtomicInteger();
        LlmTransport transport = (request, timeout) -> {
            calls.incrementAndGet();
            return response().withStatusCode(200).withBody("{\"message\":{\"content\":\"yes\"}}");
        };
        LlmCompletionService service = new LlmCompletionService(transport);
        int promptLength = 512 * 1024;
        int prompts = (int) (2 * LlmCompletionService.MAX_CACHE_BYTES / promptLength);

        for (int i = 0; i < prompts; i++) {
            service.complete(ollama(), prompt(i + repeat('p', promptLength)));
        }
        assertThat(service.cachedBytes() <= LlmCompletionService.MAX_CACHE_BYTES, is(true));
        assertThat(service.cachedCompletions() < prompts, is(true));

        service.complete(ollama(), prompt(0 + repeat('p', promptLength)));
        assertThat(calls.get(), is(prompts + 1));
    }

    @Test
    public void returnsEmptyForNullBackend() {
        LlmTransport transport = (request, timeout) -> response().withStatusCode(200).withBody("{}");
        assertThat(new LlmCompletionService(transport).complete(null, prompt()).isPresent(), is(false));
    }
}
