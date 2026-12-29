package org.mockserver.mock.action.http;

import org.mockserver.authentication.authorization.ControlPlaneNamespaceBinding;
import org.mockserver.configuration.Configuration;
import org.mockserver.file.FileBodyException;
import org.mockserver.model.Body;
import org.mockserver.model.FileBody;

/**
 * While {@code controlPlaneNamespaceMapping} is set, a FILE body that a response, forward or webhook template renders is
 * refused before the file is read, for every expectation whoever created it: rendered text cannot be checked when the
 * expectation is created, so a template could otherwise build a FILE body for any server file. A FILE body written
 * directly in an expectation is unaffected.
 */
final class TemplatedFileBodyRefusal {

    static final String REASON = "a template rendered a FILE body, which is refused while controlPlaneNamespaceMapping is set";

    private TemplatedFileBodyRefusal() {
    }

    /**
     * @throws FileBodyException, which the action handler answers with a logged 500 that does not show the path, when
     *                            {@code body} must be refused
     */
    static void refuseIfFileBody(Configuration configuration, Body<?> body) {
        if (body instanceof FileBody fileBody && ControlPlaneNamespaceBinding.configured(configuration)) {
            throw new FileBodyException(fileBody.getFilePath(), new IllegalStateException(REASON));
        }
    }
}
