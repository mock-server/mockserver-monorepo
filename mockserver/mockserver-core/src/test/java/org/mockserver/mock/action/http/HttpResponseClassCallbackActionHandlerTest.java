package org.mockserver.mock.action.http;

import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.action.ExpectationResponseCallback;
import org.mockserver.mock.action.http.HttpResponseClassCallbackActionHandler;
import org.mockserver.model.HttpClassCallback;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.core.Is.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockserver.model.HttpClassCallback.callback;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * @author jamesdbloom
 */
public class HttpResponseClassCallbackActionHandlerTest {

    @Test
    public void shouldLogAnUnloadableClassUnderTheRequestsCorrelationId() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);

        new HttpResponseClassCallbackActionHandler(mockServerLogger).handle(callback("org.mockserver.mock.action.FooBar"), (HttpRequest) request().withLogCorrelationId("some-correlation-id"));

        ArgumentCaptor<LogEntry> logged = ArgumentCaptor.forClass(LogEntry.class);
        verify(mockServerLogger).logEvent(logged.capture());
        assertThat(logged.getValue().getCorrelationId(), is("some-correlation-id"));
        assertThat(logged.getValue().getMessageFormat(), containsString("ClassNotFoundException"));
    }

    @Test
    public void shouldHandleInvalidClass() {
        // given
        HttpClassCallback httpClassCallback = callback("org.mockserver.mock.action.FooBar");
        httpClassCallback.setExpectationId("callback-expectation");

        // when
        HttpResponse actualHttpResponse = new HttpResponseClassCallbackActionHandler(new MockServerLogger()).handle(httpClassCallback, (HttpRequest) request().withBody("some_body").withLogCorrelationId("some-correlation-id"));

        // then: 502, not the 404 a request that matched nothing gets, naming the expectation but never the class
        assertThat(actualHttpResponse.getStatusCode(), is(502));
        assertThat(actualHttpResponse.getFirstHeader("x-mockserver-error-kind"), is("CALLBACK_FAILED"));
        assertThat(actualHttpResponse.getFirstHeader("x-mockserver-correlation-id"), is("some-correlation-id"));
        assertThat(actualHttpResponse.getBodyAsString(), is("expectation callback-expectation matched, but its callback class could not be loaded or created\n"
            + "fix: check the class is on MockServer's classpath, implements the callback interface for its action and has a public no-argument constructor; see the MockServer log entry with this correlation id for the exception\n"
            + "correlation id: some-correlation-id\n"
            + "kind: CALLBACK_FAILED\n"
            + "docs: https://www.mock-server.com/mock_server/errors.html#CALLBACK_FAILED"));
        assertThat(actualHttpResponse.getBodyAsString(), not(containsString("FooBar")));
    }

    @Test
    public void shouldHandleValidLocalClass() {
        // given
        HttpClassCallback httpClassCallback = callback("org.mockserver.mock.action.http.HttpResponseClassCallbackActionHandlerTest$TestCallback");

        // when
        HttpResponse actualHttpResponse = new HttpResponseClassCallbackActionHandler(new MockServerLogger()).handle(httpClassCallback, request().withBody("some_body"));

        // then
        assertThat(actualHttpResponse, is(response("some_body")));
    }

    public static class TestCallback implements ExpectationResponseCallback {

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            return response(httpRequest.getBodyAsString());
        }
    }
}
