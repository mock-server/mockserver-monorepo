package org.mockserver.matchers;

import org.mockserver.mock.Expectation;
import org.mockserver.mock.listeners.MockServerMatcherNotifier;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.RequestDefinition;

import java.util.List;

public interface HttpRequestMatcher extends Matcher<RequestDefinition> {

    List<HttpRequest> getHttpRequests();

    boolean matches(final RequestDefinition request);

    boolean matches(MatchDifference context, RequestDefinition httpRequest);

    Expectation getExpectation();

    boolean update(Expectation expectation);

    /**
     * Builds and validates this matcher's criterion for {@code expectation} without changing anything a concurrent
     * {@link #matches} can see, and returns the step that applies it, or {@code null} when {@code expectation} is
     * already this matcher's. Throws when {@code expectation} is rejected, leaving this matcher exactly as it was.
     * Run the returned step straight away, on the same writer, as {@link #update(Expectation)} does.
     */
    Runnable prepareUpdate(Expectation expectation);

    boolean update(RequestDefinition requestDefinition);

    @SuppressWarnings("UnusedReturnValue")
    HttpRequestMatcher setResponseInProgress(boolean responseInProgress);

    boolean isResponseInProgress();

    MockServerMatcherNotifier.Cause getSource();

    @SuppressWarnings("UnusedReturnValue")
    HttpRequestMatcher withSource(MockServerMatcherNotifier.Cause source);

    boolean isActive();

}
