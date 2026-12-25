package org.mockserver.netty.integration;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Messages a client sends to the callback and dashboard WebSockets, padded to an exact size.
 */
public final class ControlPlaneWebSocketMessages {

    public static final String CALLBACK_PATH = "/_mockserver_callback_websocket";
    public static final String DASHBOARD_PATH = "/_mockserver_ui_websocket";
    private static final Pattern CORRELATION_ID = Pattern.compile("WebSocketCorrelationId\\\\\"\\s*:\\s*\\[?\\s*\\\\\"([^\\\\\"]+)\\\\\"");

    private ControlPlaneWebSocketMessages() {
    }

    /**
     * @return the correlation id in a callback request the server sent, or null if it has none
     */
    public static String correlationId(String callbackRequest) {
        Matcher matcher = CORRELATION_ID.matcher(callbackRequest);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * A callback reply of status 201 whose body is {@code body}.
     */
    public static String callbackReply(String correlationId, String body) {
        return "{\"type\":\"org.mockserver.model.HttpResponse\",\"value\":\"{\\\"statusCode\\\":201,"
            + "\\\"headers\\\":{\\\"WebSocketCorrelationId\\\":[\\\"" + correlationId + "\\\"]},"
            + "\\\"body\\\":\\\"" + body + "\\\"}\"}";
    }

    /**
     * A callback reply exactly {@code length} bytes long, its body padded with 'x'.
     */
    public static byte[] callbackReplyOfLength(String correlationId, int length) {
        int padding = length - callbackReply(correlationId, "").length();
        return callbackReply(correlationId, "x".repeat(padding)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The length of the body of {@link #callbackReplyOfLength}.
     */
    public static int callbackReplyBodyLength(String correlationId, int length) {
        return length - callbackReply(correlationId, "").length();
    }

    /**
     * A dashboard filter exactly {@code length} bytes long, padded with spaces.
     */
    public static byte[] dashboardFilterOfLength(int length) {
        String start = "{\"path\":\"/some/path\"";
        return (start + " ".repeat(length - start.length() - 1) + "}").getBytes(StandardCharsets.UTF_8);
    }
}
