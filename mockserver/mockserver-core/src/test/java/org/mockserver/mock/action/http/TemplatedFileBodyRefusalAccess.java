package org.mockserver.mock.action.http;

import org.mockserver.configuration.Configuration;
import org.mockserver.model.Body;

/**
 * Lets a test in another package call {@link TemplatedFileBodyRefusal#refuseIfFileBody} directly, with no reflection
 * that would allocate.
 */
public final class TemplatedFileBodyRefusalAccess {

    private TemplatedFileBodyRefusalAccess() {
    }

    public static void refuseIfFileBody(Configuration configuration, Body<?> body) {
        TemplatedFileBodyRefusal.refuseIfFileBody(configuration, body);
    }
}
