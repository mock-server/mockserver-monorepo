package org.mockserver.mock.action.http;

import org.junit.Rule;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.action.ExpectationForwardCallback;
import org.mockserver.mock.action.ExpectationResponseCallback;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.time.FixedTime;
import org.slf4j.event.Level;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.core.Is.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockserver.model.HttpClassCallback.callback;
import static org.mockserver.model.HttpRequest.request;

/**
 * A callback that fails, fails on every request it matches: its failure is logged the first time, then at most once a
 * minute. A request that does not fail logs nothing more than before.
 */
public class RepeatedCallbackFailureLogTest {

    // pins the limiter's clock on this thread, so every failure below falls in the same minute
    @Rule
    public final FixedTime fixedTime = new FixedTime();

    @Test
    public void shouldLogAMissingResponseCallbackClassOnceForManyRequests() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);
        HttpResponseClassCallbackActionHandler handler = new HttpResponseClassCallbackActionHandler(mockServerLogger);

        for (int i = 0; i < 5; i++) {
            assertThat(handler.handle(callback("org.mockserver.mock.action.NotThere"), (HttpRequest) request().withLogCorrelationId("id-" + i)).getStatusCode(), is(502));
        }

        ArgumentCaptor<LogEntry> logged = ArgumentCaptor.forClass(LogEntry.class);
        verify(mockServerLogger, times(1)).logEvent(logged.capture());
        assertThat(logged.getValue().getCorrelationId(), is("id-0"));
        assertThat(logged.getValue().getMessageFormat(), containsString("ClassNotFoundException"));
    }

    @Test
    public void shouldLogEachDifferentCallbackFailureOnItsOwn() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);
        HttpResponseClassCallbackActionHandler handler = new HttpResponseClassCallbackActionHandler(mockServerLogger);

        handler.handle(callback("org.mockserver.mock.action.NotThere"), request());
        handler.handle(callback("org.mockserver.mock.action.AlsoNotThere"), request());
        handler.handle(callback("org.mockserver.mock.action.NotThere"), request());

        verify(mockServerLogger, times(2)).logEvent(any(LogEntry.class));
    }

    @Test
    public void shouldNotLogAWorkingCallback() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);
        HttpResponseClassCallbackActionHandler handler = new HttpResponseClassCallbackActionHandler(mockServerLogger);

        for (int i = 0; i < 3; i++) {
            assertThat(handler.handle(callback(HttpResponseClassCallbackActionHandlerTest.TestCallback.class.getName()), request().withBody("b")).getBodyAsString(), is("b"));
        }

        verify(mockServerLogger, times(0)).logEvent(any(LogEntry.class));
    }

    @Test
    public void shouldLogAMissingForwardCallbackClassOnceForManyRequests() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);
        HttpForwardClassCallbackActionHandler handler = new HttpForwardClassCallbackActionHandler(mockServerLogger, Configuration.configuration(), null);

        for (int i = 0; i < 4; i++) {
            handler.handle(callback("org.mockserver.mock.action.NotThere"), request());
        }

        verify(mockServerLogger, times(1)).logEvent(any(LogEntry.class));
    }

    @Test
    public void shouldLogAMissingCallbackClientOnceForManyRequests() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);
        when(mockServerLogger.isEnabledForInstance(any(Level.class))).thenReturn(true);
        WebSocketClientRegistry registry = new WebSocketClientRegistry(Configuration.configuration(), mockServerLogger);

        for (int i = 0; i < 3; i++) {
            assertThat(registry.sendClientMessage("gone-client", request("/x"), null), is(false));
        }

        ArgumentCaptor<LogEntry> logged = ArgumentCaptor.forClass(LogEntry.class);
        verify(mockServerLogger, times(1)).logEvent(logged.capture());
        List<LogEntry> entries = logged.getAllValues();
        assertThat(entries.get(0).getMessageFormat(), containsString("client gone-client not found"));
    }

    @Test
    public void shouldLogEachExceptionAResponseCallbackThrowsOnItsOwnWhenTheMessagesAreTheSame() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);
        HttpResponseClassCallbackActionHandler handler = new HttpResponseClassCallbackActionHandler(mockServerLogger);

        for (String path : List.of("/state", "/argument", "/state", "/argument", "/null-state", "/null-argument", "/null-state")) {
            assertThat(handler.handle(callback(ThrowingCallback.class.getName()), request(path)).getStatusCode(), is(502));
        }

        ArgumentCaptor<LogEntry> logged = ArgumentCaptor.forClass(LogEntry.class);
        verify(mockServerLogger, times(4)).logEvent(logged.capture());
        assertThat(logged.getAllValues().get(0).getThrowable().getClass(), is(IllegalStateException.class));
        assertThat(logged.getAllValues().get(1).getThrowable().getClass(), is(IllegalArgumentException.class));
        assertThat(logged.getAllValues().get(2).getThrowable().getClass(), is(IllegalStateException.class));
        assertThat(logged.getAllValues().get(3).getThrowable().getClass(), is(IllegalArgumentException.class));
    }

    @Test
    public void shouldLogEachExceptionAForwardCallbackThrowsOnItsOwnWhenTheMessagesAreTheSame() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);
        HttpForwardClassCallbackActionHandler handler = new HttpForwardClassCallbackActionHandler(mockServerLogger, Configuration.configuration(), null);

        for (String path : List.of("/state", "/argument", "/state", "/argument")) {
            handler.handle(callback(ThrowingForwardCallback.class.getName()), request(path));
        }

        ArgumentCaptor<LogEntry> logged = ArgumentCaptor.forClass(LogEntry.class);
        verify(mockServerLogger, times(2)).logEvent(logged.capture());
        assertThat(logged.getAllValues().get(0).getThrowable().getClass(), is(IllegalStateException.class));
        assertThat(logged.getAllValues().get(1).getThrowable().getClass(), is(IllegalArgumentException.class));
    }

    private static RuntimeException exceptionFor(HttpRequest httpRequest) {
        String path = httpRequest.getPath().getValue();
        String message = path.startsWith("/null-") ? null : "the same message";
        return path.endsWith("state") ? new IllegalStateException(message) : new IllegalArgumentException(message);
    }

    public static class ThrowingCallback implements ExpectationResponseCallback {

        @Override
        public HttpResponse handle(HttpRequest httpRequest) {
            throw exceptionFor(httpRequest);
        }
    }

    public static class ThrowingForwardCallback implements ExpectationForwardCallback {

        @Override
        public HttpRequest handle(HttpRequest httpRequest) {
            throw exceptionFor(httpRequest);
        }
    }
}
