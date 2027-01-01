package org.mockserver.mock.action.http;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Action;
import org.mockserver.model.Header;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpSseResponse;
import org.mockserver.model.RecordingHeaders;
import org.slf4j.event.Level;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_RESPONSE;
import static org.mockserver.model.HttpResponse.response;

/**
 * Logs the response of one mocked LLM stream once, when the stream ends, as the {@code EXPECTATION_RESPONSE} entry a
 * mocked response that is not streamed gets. A stream that sent every event unchanged is logged as its codec's whole
 * form, marked {@link RecordingHeaders#STREAMED_WHOLE_FORM}. One that chaos or a breakpoint changed, or that ended
 * early, is logged as the head that was sent and no body, marked {@link RecordingHeaders#STREAM_TRUNCATED} with a
 * {@link RecordingHeaders#STREAM_INCOMPLETE_REASON}; one that never sent its head is logged with no response.
 * <p>
 * It stands in for the stream's {@code responseEnded} callback, which it runs, so a stream that is not recorded
 * carries nothing more through its per-event callbacks.
 */
final class MockedStreamRecording implements Runnable {

    static final String CLIENT_CLOSED = "client-closed";
    static final String WRITE_FAILED = "write-failed";
    static final String MOCKSERVER_ERROR = "mockserver-error";
    static final String BREAKPOINT_CLOSED = "breakpoint-closed";
    static final String BREAKPOINT_MODIFIED = "breakpoint-modified";
    static final String BREAKPOINT_DROPPED = "breakpoint-dropped";
    static final String BREAKPOINT_INJECTED = "breakpoint-injected";
    static final String CHAOS_TRUNCATED = "chaos-truncated";
    static final String CHAOS_MALFORMED_EVENT = "chaos-malformed-event";
    static final String WHOLE_FORM_NOT_ENCODED = "whole-form-not-encoded";
    static final String MOCKSERVER_STOPPED = "mockserver-stopped";

    private final MockServerLogger mockServerLogger;
    private final OpenMockedStreams openStreams;
    private final HttpRequest request;
    private final Action action;
    private final AtomicBoolean recorded = new AtomicBoolean();
    private final ChannelFutureListener recordOnClose = future -> cut(CLIENT_CLOSED);
    private volatile HttpSseResponse head;
    private volatile HttpResponse wholeForm;
    private volatile String alteration;
    private volatile Channel channel;
    private Runnable responseEnded;

    MockedStreamRecording(MockServerLogger mockServerLogger, OpenMockedStreams openStreams, HttpRequest request, Action action) {
        this.mockServerLogger = mockServerLogger;
        this.openStreams = openStreams;
        this.request = request;
        this.action = action;
        if (openStreams != null) {
            openStreams.add(this);
        }
    }

    String correlationId() {
        return request.getLogCorrelationId();
    }

    String expectationId() {
        return action.getExpectationId();
    }

    /** Returns this, which runs {@code responseEnded} when the stream ends, to pass where that callback goes. */
    Runnable endingWith(Runnable responseEnded) {
        this.responseEnded = responseEnded;
        return this;
    }

    @Override
    public void run() {
        if (responseEnded != null) {
            responseEnded.run();
        }
    }

    /**
     * The stream about to be sent and the reply's whole form, or {@code null} when it could not be encoded.
     */
    void streaming(HttpSseResponse head, HttpResponse wholeForm, String alteration) {
        this.wholeForm = wholeForm;
        this.alteration = alteration != null ? alteration : (wholeForm == null ? WHOLE_FORM_NOT_ENCODED : null);
        this.head = head;
    }

    /** The head was written: from now on the response is the head, and a close before the end cuts the stream. */
    void headWritten(Channel channel) {
        this.channel = channel;
        channel.closeFuture().addListener(recordOnClose);
    }

    /** What was sent is not the reply: the first reason given is kept. */
    void altered(String reason) {
        if (alteration == null) {
            alteration = reason;
        }
    }

    /** Every event and the end of the body were written. */
    void complete() {
        record(null);
    }

    /** @return false when the stream was already logged */
    boolean cut(String reason) {
        return record(reason);
    }

    private boolean record(String cutReason) {
        if (!recorded.compareAndSet(false, true)) {
            return false;
        }
        try {
            log(CLIENT_CLOSED.equals(cutReason) && openStreams != null && openStreams.isStopping() ? MOCKSERVER_STOPPED : cutReason);
        } finally {
            // only once the entry is published, so explain always finds one or the other
            if (openStreams != null) {
                openStreams.remove(this);
            }
        }
        return true;
    }

    private void log(String cutReason) {
        Channel channel = this.channel;
        if (channel != null) {
            channel.closeFuture().removeListener(recordOnClose);
        }
        HttpSseResponse head = channel != null ? this.head : null;
        if (head == null) {
            // nothing reached the client, so there is no response to stand behind
            mockServerLogger.logEvent(entry()
                .setMessageFormat("returning streaming LLM response for request:{}for action:{}from expectation:{}")
                .setArguments(request, action, action.getExpectationId()));
            return;
        }
        String reason = cutReason != null ? cutReason : alteration;
        HttpResponse response;
        if (reason == null) {
            response = HttpActionHandler.withEffectiveStatusCode(wholeForm).withHeader(RecordingHeaders.STREAMED_WHOLE_FORM, "true");
        } else {
            response = response().withStatusCode(head.getStatusCode() != null ? head.getStatusCode() : 200);
            if (head.getHeaders() != null) {
                for (Header header : head.getHeaders().getEntries()) {
                    response.withHeader(header);
                }
            }
            response
                .withHeader(RecordingHeaders.STREAMED, "true")
                .withHeader(RecordingHeaders.STREAM_TRUNCATED, "true")
                .withHeader(RecordingHeaders.STREAM_INCOMPLETE_REASON, reason);
        }
        mockServerLogger.logEvent(entry()
            .setHttpResponse(response)
            .setMessageFormat("returning response:{}for request:{}for action:{}from expectation:{}")
            .setArguments(response, request, action, action.getExpectationId()));
    }

    private LogEntry entry() {
        return new LogEntry()
            .setType(EXPECTATION_RESPONSE)
            .setLogLevel(Level.INFO)
            .setCorrelationId(request.getLogCorrelationId())
            .setHttpRequest(request)
            .setExpectationId(action.getExpectationId());
    }
}
