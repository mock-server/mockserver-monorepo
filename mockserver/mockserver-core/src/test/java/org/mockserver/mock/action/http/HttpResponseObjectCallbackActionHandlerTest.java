package org.mockserver.mock.action.http;

import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.configuration.Configuration;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.closurecallback.websocketregistry.WebSocketResponseCallback;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpObjectCallback;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.model.HttpResponse.response;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.*;
import static org.mockserver.model.HttpRequest.request;

/**
 * @author jamesdbloom
 */
public class HttpResponseObjectCallbackActionHandlerTest {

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
        new HttpResponseObjectCallbackActionHandler(mockHttpStateHandler).handle(mock(HttpActionHandler.class), httpObjectCallback, request, mockResponseWriter, true, null);

        // then
        verify(mockWebSocketClientRegistry).registerResponseCallbackHandler(any(String.class), any(String.class), any(WebSocketResponseCallback.class));
        verify(mockWebSocketClientRegistry).sendClientMessage(eq("some_clientId"), any(HttpRequest.class), isNull());
    }

    @Test
    public void shouldAnswerBadGatewayWhenTheCallbackClientIsNotConnected() {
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
        new HttpResponseObjectCallbackActionHandler(mockHttpStateHandler).handle(mockActionHandler, httpObjectCallback, request, mockResponseWriter, true, null);

        // then
        verify(mockWebSocketClientRegistry).registerResponseCallbackHandler(any(String.class), any(String.class), any(WebSocketResponseCallback.class));
        verify(mockWebSocketClientRegistry).sendClientMessage(eq("some_clientId"), any(HttpRequest.class), isNull());
        ArgumentCaptor<HttpResponse> written = ArgumentCaptor.forClass(HttpResponse.class);
        verify(mockActionHandler).writeResponseActionResponse(written.capture(), same(mockResponseWriter), same(request), same(httpObjectCallback), eq(true), isNull(), isNull());
        assertThat(written.getValue().getStatusCode(), is(502));
        assertThat(written.getValue().getFirstHeader("x-mockserver-error-kind"), is("CALLBACK_FAILED"));
        assertThat(written.getValue().getBodyAsString(), startsWith("the matched expectation matched, but its callback client is not connected\n"));
        assertThat(written.getValue().getBodyAsString(), not(containsString("some_clientId")));
    }

    @Test
    public void shouldLeaveNoCallbackStateWhenTheRequestCannotBeSentToTheClient() {
        // given
        WebSocketClientRegistry webSocketClientRegistry = new WebSocketClientRegistry(Configuration.configuration(), new MockServerLogger());
        HttpState mockHttpStateHandler = mock(HttpState.class);
        when(mockHttpStateHandler.getWebSocketClientRegistry()).thenReturn(webSocketClientRegistry);
        when(mockHttpStateHandler.getMockServerLogger()).thenReturn(new MockServerLogger());

        // when
        new HttpResponseObjectCallbackActionHandler(mockHttpStateHandler).handle(mock(HttpActionHandler.class), new HttpObjectCallback().withClientId("unregistered_clientId"), request().withBody("some_body"), mock(ResponseWriter.class), true, null);

        // then
        assertThat(webSocketClientRegistry.pendingCallbackCount(), is(0));
    }

    @Test
    public void shouldAnswerOnceWhenAReplyAndTheClientGoingBothArrive() {
        for (boolean replyFirst : new boolean[]{true, false}) {
            // given
            HttpActionHandler mockActionHandler = mock(HttpActionHandler.class);
            WebSocketClientRegistry mockWebSocketClientRegistry = mock(WebSocketClientRegistry.class);
            HttpState mockHttpStateHandler = mock(HttpState.class);
            when(mockHttpStateHandler.getWebSocketClientRegistry()).thenReturn(mockWebSocketClientRegistry);
            when(mockHttpStateHandler.getMockServerLogger()).thenReturn(new MockServerLogger());
            when(mockWebSocketClientRegistry.sendClientMessage(eq("some_clientId"), any(HttpRequest.class), isNull())).thenReturn(true);
            new HttpResponseObjectCallbackActionHandler(mockHttpStateHandler).handle(mockActionHandler, new HttpObjectCallback().withClientId("some_clientId"), request().withBody("some_body"), mock(ResponseWriter.class), true, null);
            ArgumentCaptor<WebSocketResponseCallback> callback = ArgumentCaptor.forClass(WebSocketResponseCallback.class);
            verify(mockWebSocketClientRegistry).registerResponseCallbackHandler(eq("some_clientId"), any(String.class), callback.capture());

            // when
            if (replyFirst) {
                callback.getValue().handle(response().withStatusCode(201));
                callback.getValue().clientGone();
            } else {
                callback.getValue().clientGone();
                callback.getValue().handle(response().withStatusCode(201));
            }

            // then
            verify(mockActionHandler, times(1)).writeResponseActionResponse(any(HttpResponse.class), any(), any(), any(), anyBoolean(), any(), any());
            verify(mockActionHandler, times(replyFirst ? 0 : 1)).markGenerated(any());
        }
    }
}
