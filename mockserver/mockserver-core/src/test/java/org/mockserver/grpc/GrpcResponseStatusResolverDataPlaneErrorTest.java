package org.mockserver.grpc;

import org.junit.Test;
import org.mockserver.error.DataPlaneError;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.model.HttpResponse;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A gRPC client sees one line of status text: for a MockServer data-plane error it is the error's first line, and for
 * an unmatched request it carries the closest-match hint, which names no value.
 */
public class GrpcResponseStatusResolverDataPlaneErrorTest {

    @Test
    public void shouldCarryTheFirstLineOfADataPlaneError() {
        MockServerError error = DataPlaneError.error(ErrorKind.CALLBACK_FAILED, DataPlaneError.matchedBut("e-1", "its callback client is not connected"), (org.mockserver.model.HttpRequest) request().withLogCorrelationId("c-1"))
            .fix("keep the client running")
            .build();

        GrpcResponseStatusResolver.ResolvedStatus status = GrpcResponseStatusResolver.resolve(DataPlaneError.response(error));

        assertThat(status.isTransportFailure(), is(true));
        assertThat(status.message(), is("expectation e-1 matched, but its callback client is not connected"));
    }

    @Test
    public void shouldCarryTheClosestMatchHintOfAnUnmatchedRequest() {
        HttpResponse notFound = response().withStatusCode(404).withReasonPhrase("Not Found")
            .withHeader("x-mockserver-closest-match-hint", "expectation e-2: body did not match (json mismatch)");

        assertThat(GrpcResponseStatusResolver.resolve(notFound).message(), is("MockServer returned HTTP 404 Not Found; closest match: expectation e-2: body did not match (json mismatch)"));
    }

    @Test
    public void shouldKeepTheHttpStatusForAnyOtherResponse() {
        HttpResponse unavailable = response().withStatusCode(503).withReasonPhrase("Service Unavailable").withBody("a body that is not a MockServer error");

        assertThat(GrpcResponseStatusResolver.resolve(unavailable).message(), is("MockServer returned HTTP 503 Service Unavailable"));
    }
}
