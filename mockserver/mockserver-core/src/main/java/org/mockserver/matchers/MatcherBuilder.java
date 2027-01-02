package org.mockserver.matchers;

import org.mockserver.cache.LRUCache;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.AnyOfRequestDefinition;
import org.mockserver.model.BinaryRequestDefinition;
import org.mockserver.model.ConditionalRequestDefinition;
import org.mockserver.model.DnsRequestDefinition;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.model.RequestDefinition;

import static java.util.concurrent.TimeUnit.MINUTES;

/**
 * @author jamesdbloom
 */
public class MatcherBuilder {

    private final Configuration configuration;
    private final MockServerLogger mockServerLogger;
    private final LRUCache<RequestDefinition, HttpRequestMatcher> requestMatcherLRUCache;

    public MatcherBuilder(Configuration configuration, MockServerLogger mockServerLogger) {
        this.configuration = configuration;
        this.mockServerLogger = mockServerLogger;
        this.requestMatcherLRUCache = new LRUCache<>(mockServerLogger, 250, MINUTES.toMillis(10));
    }

    /**
     * @throws UnusableMatcherException when {@code requestDefinition} cannot be built into a matcher, such as when it
     *                                  holds a schema that does not compile
     */
    public HttpRequestMatcher transformsToMatcher(RequestDefinition requestDefinition) {
        HttpRequestMatcher httpRequestMatcher = requestMatcherLRUCache.get(requestDefinition);
        if (httpRequestMatcher == null) {
            try {
                httpRequestMatcher = newMatcher(requestDefinition);
                httpRequestMatcher.update(requestDefinition);
            } catch (UnusableMatcherException | org.mockserver.error.MockServerErrorException alreadyDescribed) {
                throw alreadyDescribed;
            } catch (IllegalArgumentException unusable) {
                throw new UnusableMatcherException(requestDefinition, unusable);
            } catch (com.networknt.schema.SchemaException uncompilable) {
                // the library's text can name its classes, so the caller is told only what failed
                throw new UnusableMatcherException(requestDefinition, "the JSON schema cannot be compiled", uncompilable);
            }
            requestMatcherLRUCache.put(requestDefinition, httpRequestMatcher);
        }
        return httpRequestMatcher;
    }

    public HttpRequestMatcher transformsToMatcher(Expectation expectation) {
        HttpRequestMatcher httpRequestMatcher = newMatcher(expectation.getHttpRequest());
        httpRequestMatcher.update(expectation);
        return httpRequestMatcher;
    }

    /**
     * Whether {@code matcher} is of the class this builder makes for {@code requestDefinition}, so it can take
     * {@code requestDefinition} by an in-place update; a matcher of another class would compile it to nothing.
     */
    public static boolean canUpdateInPlace(HttpRequestMatcher matcher, RequestDefinition requestDefinition) {
        return matcher.getClass() == matcherClassFor(requestDefinition);
    }

    static Class<? extends HttpRequestMatcher> matcherClassFor(RequestDefinition requestDefinition) {
        if (requestDefinition instanceof OpenAPIDefinition) {
            return HttpRequestsPropertiesMatcher.class;
        } else if (requestDefinition instanceof BinaryRequestDefinition) {
            return BinaryRequestPropertiesMatcher.class;
        } else if (requestDefinition instanceof DnsRequestDefinition) {
            return DnsRequestPropertiesMatcher.class;
        } else if (requestDefinition instanceof ConditionalRequestDefinition) {
            return ConditionalRequestMatcher.class;
        } else if (requestDefinition instanceof AnyOfRequestDefinition) {
            return AnyOfRequestMatcher.class;
        } else {
            return HttpRequestPropertiesMatcher.class;
        }
    }

    private HttpRequestMatcher newMatcher(RequestDefinition requestDefinition) {
        Class<? extends HttpRequestMatcher> matcherClass = matcherClassFor(requestDefinition);
        if (matcherClass == HttpRequestsPropertiesMatcher.class) {
            return new HttpRequestsPropertiesMatcher(configuration, mockServerLogger);
        } else if (matcherClass == BinaryRequestPropertiesMatcher.class) {
            return new BinaryRequestPropertiesMatcher(configuration, mockServerLogger);
        } else if (matcherClass == DnsRequestPropertiesMatcher.class) {
            return new DnsRequestPropertiesMatcher(configuration, mockServerLogger);
        } else if (matcherClass == ConditionalRequestMatcher.class) {
            return new ConditionalRequestMatcher(configuration, mockServerLogger);
        } else if (matcherClass == AnyOfRequestMatcher.class) {
            return new AnyOfRequestMatcher(configuration, mockServerLogger);
        } else {
            return new HttpRequestPropertiesMatcher(configuration, mockServerLogger);
        }
    }

}
