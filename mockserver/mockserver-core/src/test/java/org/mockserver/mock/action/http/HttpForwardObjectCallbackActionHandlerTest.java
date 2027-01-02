package org.mockserver.mock.action.http;

import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.closurecallback.websocketregistry.WebSocketRequestCallback;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpObjectCallback;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;

import java.util.concurrent.ExecutionException;

import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.model.HttpResponse.response;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.mockito.Mockito.*;
import static org.mockserver.model.HttpRequest.request;

/**
 * @author jamesdbloom
 */
public class HttpForwardObjectCallbackActionHandlerTest {

    @Test
    public void shouldHandleHttpRequests() {
        // given
        WebSocketClientRegistry mockWebSocketClientRegistry = mock(WebSocketClientRegistry.class);
        HttpState mockHttpStateHandler = mock(HttpState.class);
        HttpObjectCallback httpObjectCallback = new HttpObjectCallback().withClientId("some_clientId");
        HttpRequest request = request().withBody("some_body");
        ResponseWriter mockResponseWriter = mock(ResponseWriter.class);
        when(mockHttpStateHandler.getWebSocketClientRegistry()).thenReturn(mockWebSocketClientRegistry);
        when(mockHttpStateHandler.getMockServerLogger()).thenReturn(new MockServerLogger());

        // when
        new HttpForwardObjectCallbackActionHandler(mockHttpStateHandler, Configuration.configuration(), null).handle(mock(HttpActionHandler.class), httpObjectCallback, request, mockResponseWriter, true, null);

        // then
        verify(mockWebSocketClientRegistry).registerForwardCallbackHandler(any(String.class), any(String.class), any(WebSocketRequestCallback.class));
        verify(mockWebSocketClientRegistry).sendClientMessage(eq("some_clientId"), any(HttpRequest.class), isNull());
    }

    @Test
    public void shouldAnswerBadGatewayWhenTheCallbackClientIsNotConnected() throws ExecutionException, InterruptedException {
        // given
        HttpActionHandler mockActionHandler = mock(HttpActionHandler.class);
        HttpState mockHttpStateHandler = mock(HttpState.class);
        WebSocketClientRegistry mockWebSocketClientRegistry = mock(WebSocketClientRegistry.class);
        HttpObjectCallback httpObjectCallback = new HttpObjectCallback().withClientId("some_clientId");
        HttpRequest request = request().withBody("some_body");
        ResponseWriter mockResponseWriter = mock(ResponseWriter.class);
        when(mockHttpStateHandler.getWebSocketClientRegistry()).thenReturn(mockWebSocketClientRegistry);
        when(mockHttpStateHandler.getMockServerLogger()).thenReturn(new MockServerLogger());
        when(mockWebSocketClientRegistry.sendClientMessage(eq("some_clientId"), any(HttpRequest.class), isNull())).thenReturn(false);

        // when
        new HttpForwardObjectCallbackActionHandler(mockHttpStateHandler, Configuration.configuration(), null).handle(mockActionHandler, httpObjectCallback, request, mockResponseWriter, true, null);

        // then
        verify(mockWebSocketClientRegistry).registerForwardCallbackHandler(any(String.class), any(String.class), any(WebSocketRequestCallback.class));
        verify(mockWebSocketClientRegistry).sendClientMessage(eq("some_clientId"), any(HttpRequest.class), isNull());
        ArgumentCaptor<HttpForwardActionResult> httpForwardActionResultArgumentCaptor = ArgumentCaptor.forClass(HttpForwardActionResult.class);
        verify(mockActionHandler).writeForwardActionResponse(httpForwardActionResultArgumentCaptor.capture(), same(mockResponseWriter), same(request), same(httpObjectCallback), eq(true), isNull());
        HttpResponse answered = httpForwardActionResultArgumentCaptor.getValue().getHttpResponse().get();
        assertThat(answered.getStatusCode(), is(502));
        assertThat(answered.getFirstHeader("x-mockserver-error-kind"), is("CALLBACK_FAILED"));
        assertThat(answered.getBodyAsString(), startsWith("the matched expectation matched, but its callback client is not connected\n"));
    }

    @Test
    public void shouldLeaveNoCallbackStateWhenTheRequestCannotBeSentToTheClient() {
        // given
        WebSocketClientRegistry webSocketClientRegistry = new WebSocketClientRegistry(Configuration.configuration(), new MockServerLogger());
        HttpState mockHttpStateHandler = mock(HttpState.class);
        when(mockHttpStateHandler.getWebSocketClientRegistry()).thenReturn(webSocketClientRegistry);
        when(mockHttpStateHandler.getMockServerLogger()).thenReturn(new MockServerLogger());

        // when
        new HttpForwardObjectCallbackActionHandler(mockHttpStateHandler, Configuration.configuration(), null).handle(mock(HttpActionHandler.class), new HttpObjectCallback().withClientId("unregistered_clientId"), request().withBody("some_body"), mock(ResponseWriter.class), true, null);

        // then
        assertThat(webSocketClientRegistry.pendingCallbackCount(), is(0));
    }

    @Test
    public void shouldAnswerOnceWhenAnErrorReplyAndTheClientGoingBothArrive() {
        for (boolean replyFirst : new boolean[]{true, false}) {
            // given
            HttpActionHandler mockActionHandler = mock(HttpActionHandler.class);
            WebSocketClientRegistry mockWebSocketClientRegistry = mock(WebSocketClientRegistry.class);
            HttpState mockHttpStateHandler = mock(HttpState.class);
            when(mockHttpStateHandler.getWebSocketClientRegistry()).thenReturn(mockWebSocketClientRegistry);
            when(mockHttpStateHandler.getMockServerLogger()).thenReturn(new MockServerLogger());
            when(mockWebSocketClientRegistry.sendClientMessage(eq("some_clientId"), any(HttpRequest.class), isNull())).thenReturn(true);
            new HttpForwardObjectCallbackActionHandler(mockHttpStateHandler, Configuration.configuration(), null).handle(mockActionHandler, new HttpObjectCallback().withClientId("some_clientId"), request().withBody("some_body"), mock(ResponseWriter.class), true, null);
            ArgumentCaptor<WebSocketRequestCallback> callback = ArgumentCaptor.forClass(WebSocketRequestCallback.class);
            verify(mockWebSocketClientRegistry).registerForwardCallbackHandler(eq("some_clientId"), any(String.class), callback.capture());

            // when
            if (replyFirst) {
                callback.getValue().handleError(response().withStatusCode(404));
                callback.getValue().clientGone();
            } else {
                callback.getValue().clientGone();
                callback.getValue().handleError(response().withStatusCode(404));
            }

            // then
            verify(mockActionHandler, times(replyFirst ? 1 : 0)).writeResponseActionResponse(any(HttpResponse.class), any(), any(), any(), anyBoolean(), any(), any());
            verify(mockActionHandler, times(replyFirst ? 0 : 1)).writeForwardActionResponse(any(HttpForwardActionResult.class), any(), any(), any(), anyBoolean(), any());
        }
    }
}
