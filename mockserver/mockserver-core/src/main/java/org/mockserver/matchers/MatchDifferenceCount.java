package org.mockserver.matchers;

import org.mockserver.model.HttpRequest;

public class MatchDifferenceCount {

    private final HttpRequest httpRequest;
    private int failures = 0;
    // the mask a did-not-match entry's differences are shown through, made only when one is needed
    private MatchDifference.ShownValues logMask;

    public MatchDifferenceCount(HttpRequest httpRequest) {
        this.httpRequest = httpRequest;
    }

    public HttpRequest getHttpRequest() {
        return httpRequest;
    }

    @SuppressWarnings("UnusedReturnValue")
    public MatchDifferenceCount incrementFailures() {
        this.failures++;
        return this;
    }

    public int getFailures() {
        return failures;
    }

    public MatchDifference.ShownValues getLogMask() {
        return logMask;
    }

    public void setLogMask(MatchDifference.ShownValues logMask) {
        this.logMask = logMask;
    }
}
