package org.mockserver.mock.action.http;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The mocked LLM streams whose response entry is not yet logged, so a stop can log each one before the event log
 * stops, and explain can name the expectation a stream still in flight is serving.
 */
public class OpenMockedStreams {

    private final Set<MockedStreamRecording> open = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;

    void add(MockedStreamRecording recording) {
        open.add(recording);
    }

    void remove(MockedStreamRecording recording) {
        open.remove(recording);
    }

    boolean isStopping() {
        return stopping;
    }

    /**
     * From now on a stream that ends because its connection closed is logged as ended by the stop.
     */
    public void stopping() {
        stopping = true;
    }

    /**
     * Logs every stream still open as cut short by the stop; call while the event log still runs.
     *
     * @return how many were logged
     */
    public int cutAllOnStop() {
        stopping = true;
        int cut = 0;
        for (MockedStreamRecording recording : open) {
            if (recording.cut(MockedStreamRecording.MOCKSERVER_STOPPED)) {
                cut++;
            }
        }
        return cut;
    }

    /**
     * @return the id of the expectation serving the open stream of the request with this correlation id, or null
     */
    public String expectationIdOf(String correlationId) {
        if (correlationId == null) {
            return null;
        }
        for (MockedStreamRecording recording : open) {
            if (correlationId.equals(recording.correlationId())) {
                return recording.expectationId();
            }
        }
        return null;
    }
}
