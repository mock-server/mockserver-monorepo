package org.mockserver.llm.client;

import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.llm.ParsedConversation;
import org.mockserver.llm.ParsedMessage;
import org.mockserver.llm.PromptNormalizer;
import org.mockserver.model.Completion;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.NormalizationOptions;
import org.mockserver.model.ToolUse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/**
 * Orchestrates an outbound completion against a real LLM backend: looks up the
 * per-provider {@link LlmClient}, builds the request, sends it via the
 * {@link LlmTransport}, and parses the response into a {@link Completion}.
 * <p>
 * This is the single entry point used by runtime-LLM features (drift detection,
 * semantic matching). It enforces the roadmap's safety rules:
 * <ul>
 *   <li><b>Off unless configured</b> — callers resolve a backend via
 *       {@link LlmBackendResolver}; with none, the feature is simply unavailable.</li>
 *   <li><b>Fail closed</b> — any timeout, transport error, non-2xx status, or
 *       parse failure returns {@link Optional#empty()} and logs one line. A flaky
 *       network must never flip an assertion.</li>
 *   <li><b>Reproducible</b> — clients pin {@code temperature=0}/seed; responses
 *       are cached per (provider, model, base URL, normalised prompt) so a given
 *       input is stable within a run.</li>
 * </ul>
 * Never sits on the deterministic assertion/matching path itself.
 */
public class LlmCompletionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(LlmCompletionService.class);

    // The within-run reproducibility cache is bounded by count and by the estimated
    // bytes its keys (which hold the whole normalised prompt) and completions take,
    // least recently used evicted first (reproducibility is best-effort); an entry
    // larger than the byte bound is not cached.
    static final int MAX_CACHE_ENTRIES = 10_000;
    static final long MAX_CACHE_BYTES = 16L * 1024 * 1024;
    static final long CACHE_ENTRY_OVERHEAD_BYTES = 256;

    private final LlmTransport transport;
    private final LlmClientRegistry registry;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<String, CachedCompletion> cache = new LinkedHashMap<>(16, 0.75f, true);
    private long cacheBytes;

    private static final class CachedCompletion {
        private final Completion completion;
        private final long weight;

        private CachedCompletion(Completion completion, long weight) {
            this.completion = completion;
            this.weight = weight;
        }
    }

    /**
     * The live server {@link org.mockserver.configuration.Configuration}, or {@code null}. Preferred
     * over the static {@link ConfigurationProperties} store when resolving the per-request timeout,
     * so a value set over {@code PUT /mockserver/configuration} actually takes effect.
     */
    private final org.mockserver.configuration.Configuration configuration;

    public LlmCompletionService(LlmTransport transport) {
        this(transport, LlmClientRegistry.getInstance(), null);
    }

    public LlmCompletionService(LlmTransport transport, org.mockserver.configuration.Configuration configuration) {
        this(transport, LlmClientRegistry.getInstance(), configuration);
    }

    public LlmCompletionService(LlmTransport transport, LlmClientRegistry registry) {
        this(transport, registry, null);
    }

    public LlmCompletionService(LlmTransport transport, LlmClientRegistry registry, org.mockserver.configuration.Configuration configuration) {
        this.transport = transport;
        this.registry = registry;
        this.configuration = configuration;
    }

    /**
     * Complete the given prompt against the backend, or {@link Optional#empty()}
     * if no client is registered for the provider or the call fails for any
     * reason (fail-closed). Never throws.
     */
    public Optional<Completion> complete(LlmBackend backend, ParsedConversation prompt) {
        if (backend == null) {
            return Optional.empty();
        }
        Optional<LlmClient> clientOpt = registry.lookup(backend.provider());
        if (!clientOpt.isPresent()) {
            LOGGER.info("no runtime LLM client registered for provider {}, completion unavailable", backend.provider());
            return Optional.empty();
        }
        LlmClient client = clientOpt.get();

        String cacheKey = cacheKey(backend, prompt);
        Completion cached = cachedCompletion(cacheKey);
        if (cached != null) {
            return Optional.of(cached);
        }

        try {
            HttpRequest request = client.buildCompletionRequest(backend, prompt);
            // The timeout covers the full request lifecycle (DNS + connect + send +
            // response read), as NettyHttpClient blocks on a single future.get(timeout).
            long timeout = backend.timeoutMillis() != null
                ? backend.timeoutMillis()
                : (configuration != null
                    ? configuration.llmRequestTimeoutMillis()
                    : ConfigurationProperties.llmRequestTimeoutMillis());
            HttpResponse response = transport.send(request, timeout);
            // Only a 2xx is a usable completion; 1xx/3xx/4xx/5xx all fail closed so a
            // redirect or error body never gets parsed into an empty completion and cached.
            Integer status = response == null ? null : response.getStatusCode();
            if (status == null || status < 200 || status >= 300) {
                LOGGER.warn("runtime LLM call to {} returned {}, treating as no completion",
                    backend.provider(), status == null ? "no response" : status);
                return Optional.empty();
            }
            Completion completion = client.parseCompletionResponse(response);
            cacheCompletion(cacheKey, completion);
            return Optional.of(completion);
        } catch (Exception e) {
            LOGGER.warn("runtime LLM call to {} failed ({}), treating as no completion",
                backend.provider(), e.getMessage());
            return Optional.empty();
        }
    }

    private Completion cachedCompletion(String cacheKey) {
        synchronized (cacheLock) {
            CachedCompletion cached = cache.get(cacheKey);
            return cached != null ? cached.completion : null;
        }
    }

    private void cacheCompletion(String cacheKey, Completion completion) {
        long weight = CACHE_ENTRY_OVERHEAD_BYTES + cacheKey.length() + weight(completion);
        if (weight > MAX_CACHE_BYTES) {
            return;
        }
        synchronized (cacheLock) {
            CachedCompletion replaced = cache.put(cacheKey, new CachedCompletion(completion, weight));
            if (replaced != null) {
                cacheBytes -= replaced.weight;
            }
            cacheBytes += weight;
            Iterator<CachedCompletion> leastRecentlyUsed = cache.values().iterator();
            while (cache.size() > MAX_CACHE_ENTRIES || cacheBytes > MAX_CACHE_BYTES) {
                cacheBytes -= leastRecentlyUsed.next().weight;
                leastRecentlyUsed.remove();
            }
        }
    }

    /** The estimated bytes held by the completion cache, as charged against {@link #MAX_CACHE_BYTES}. */
    long cachedBytes() {
        synchronized (cacheLock) {
            return cacheBytes;
        }
    }

    int cachedCompletions() {
        synchronized (cacheLock) {
            return cache.size();
        }
    }

    private static long weight(Completion completion) {
        if (completion == null) {
            return 0;
        }
        long weight = length(completion.getText()) + length(completion.getStopReason()) + length(completion.getModel())
            + length(completion.getReasoningText()) + length(completion.getReasoningSignature())
            + length(completion.getOutputSchema()) + length(completion.getToolChoice());
        List<ToolUse> toolCalls = completion.getToolCalls();
        if (toolCalls != null) {
            for (ToolUse toolCall : toolCalls) {
                weight += CACHE_ENTRY_OVERHEAD_BYTES;
                if (toolCall != null) {
                    weight += length(toolCall.getId()) + length(toolCall.getName()) + length(toolCall.getArguments());
                }
            }
        }
        return weight;
    }

    private static long length(String value) {
        return value != null ? value.length() : 0;
    }

    private static String cacheKey(LlmBackend backend, ParsedConversation prompt) {
        StringBuilder conversation = new StringBuilder();
        for (ParsedMessage message : prompt.getMessages()) {
            conversation.append(message.getRole()).append(':')
                .append(message.getTextContent() == null ? "" : message.getTextContent()).append('\n');
        }
        String normalised = PromptNormalizer.normalize(conversation.toString(), NormalizationOptions.normalizationOptions());
        return backend.provider() + "|" + backend.model() + "|" + backend.baseUrl() + "|" + normalised;
    }
}
