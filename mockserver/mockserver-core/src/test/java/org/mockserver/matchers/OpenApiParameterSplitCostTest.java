package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.codec.ExpandedParameterDecoder;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;
import static org.mockserver.testing.AllocationMeasurement.assumeHttpRequestIsNotInstrumented;

/**
 * An OpenAPI array or object header, cookie or query parameter is matched on a split copy, so an expectation without one
 * must match its headers, cookies and query as it did before: on the request's own, with no copy. A match therefore
 * costs what matching without them costs plus what their own field matchers cost on the request's own values.
 */
public class OpenApiParameterSplitCostTest {

    private static final int OPERATIONS = 200_000;
    // the least of several measurements: background work can only add bytes, so the minimum is the code's own cost
    private static final int ATTEMPTS = 3;
    private static volatile boolean sink;
    private final Configuration configuration = configuration();
    private final MockServerLogger mockServerLogger = new MockServerLogger(OpenApiParameterSplitCostTest.class);

    @Test
    public void shouldAddNoAllocationToMatchingTheHeadersCookiesAndQueryOfAnExpectationNotFromOpenApi() {
        // C2 inlines the arms differently, so escape analysis can remove an object in one and keep it in another
        assumeC1Only("a match against a match without its headers, cookies and query plus their field matchers");
        HttpRequest fields = request().withHeader("x-ids", "a,b").withCookie("session", "a,b").withQueryStringParameter("q", "a,b");
        HttpRequestPropertiesMatcher without = matcher(request().withMethod("GET").withPath("/api"));
        HttpRequestPropertiesMatcher with = matcher(request().withMethod("GET").withPath("/api").withHeaders(fields.getHeaders()).withCookies(fields.getCookies()).withQueryStringParameters(fields.getQueryStringParameters()));
        MultiValueMapMatcher headerMatcher = new MultiValueMapMatcher(mockServerLogger, fields.getHeaders(), false);
        HashMapMatcher cookieMatcher = new HashMapMatcher(mockServerLogger, fields.getCookies(), false);
        MultiValueMapMatcher queryMatcher = new MultiValueMapMatcher(mockServerLogger, fields.getQueryStringParameters(), false);
        ExpandedParameterDecoder decoder = new ExpandedParameterDecoder(configuration, mockServerLogger);
        HttpRequest request = request().withMethod("GET").withPath("/api").withHeader("x-ids", "a,b").withHeader("accept", "*/*").withCookie("session", "a,b").withCookie("other", "x").withQueryStringParameter("q", "a,b");
        HttpRequest bare = request().withMethod("GET").withPath("/api");
        MatchDifference context = new MatchDifference(false, request).suppressMatchResultLogging();
        MatchDifference bareContext = new MatchDifference(false, bare).suppressMatchResultLogging();
        Runnable fieldMatchers = () -> {
            boolean matched = headerMatcher.matches(context, request.getHeaders()) && cookieMatcher.matches(context, request.getCookies());
            decoder.splitParameters(fields.getQueryStringParameters(), request.getQueryStringParameters());
            sink = matched && queryMatcher.matches(context, request.getQueryStringParameters());
        };
        for (int warmUp = 0; warmUp < 3; warmUp++) {
            perMatch(with, context, request, null);
            perMatch(without, context, request, fieldMatchers);
            perMatch(without, context, request, null);
            perMatch(without, bareContext, bare, null);
        }
        long separately = perMatch(without, context, request, fieldMatchers);
        long together = perMatch(with, context, request, null);
        long withoutOnARequestWithThem = perMatch(without, context, request, null);
        long withoutOnARequestWithoutThem = perMatch(without, bareContext, bare, null);
        assumeHttpRequestIsNotInstrumented();
        // an expectation without them must not read the request's headers, cookies or query at a cost
        assertThat("bytes per match of an expectation without headers, cookies or a query against a request with them (" + withoutOnARequestWithThem + ") beyond one without them (" + withoutOnARequestWithoutThem + ")", Math.max(0, withoutOnARequestWithThem - withoutOnARequestWithoutThem), lessThan(8L));
        assertThat("bytes per match of a header, a cookie and a query parameter (" + together + ") beyond a match without them plus their field matchers (" + separately + ")", Math.max(0, together - separately), lessThan(8L));
        assertThat(sink, is(true));
    }

    private HttpRequestPropertiesMatcher matcher(HttpRequest expectationRequest) {
        HttpRequestPropertiesMatcher matcher = new HttpRequestPropertiesMatcher(configuration, mockServerLogger);
        matcher.update(new Expectation(expectationRequest));
        return matcher;
    }

    private static long perMatch(HttpRequestPropertiesMatcher matcher, MatchDifference context, HttpRequest request, Runnable alsoRun) {
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long before = allocatedBytes();
            for (int i = 0; i < OPERATIONS; i++) {
                if (!matcher.matches(context, request)) {
                    throw new AssertionError("expected a match");
                }
                if (alsoRun != null) {
                    alsoRun.run();
                }
            }
            least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
        }
        return least;
    }
}
