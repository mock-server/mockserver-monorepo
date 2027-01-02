package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.serialization.ExpectationSerializer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertThrows;

public class ExpectationActionCheckTest {

    private static final String REQUEST = "\"httpRequest\": {\"path\": \"/two\"}";

    private Expectation[] deserialize(String json) {
        return new ExpectationSerializer(new MockServerLogger()).deserializeArray(json, false);
    }

    @Test
    public void shouldRefuseTwoActionsWithNoPrimaryNamingBoth() {
        Expectation[] expectations = deserialize("{" + REQUEST + ", \"httpResponse\": {\"statusCode\": 200}, \"httpForward\": {\"host\": \"localhost\"}}");

        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> ExpectationActionCheck.checkAll(expectations));

        assertThat(refused.getError().getKind(), is(ErrorKind.INVALID_EXPECTATION));
        assertThat(refused.getError().getStatus(), is(400));
        assertThat(refused.getError().getProblems().get(0).getLocation(), is("$"));
        assertThat(refused.getError().getProblems().get(0).getMessage(),
            is("the expectation has 2 actions, httpResponse and httpForward, and none is marked \"primary\": true"));
        assertThat(refused.getMessage(), startsWith("incorrect expectation json format: $: the expectation has 2 actions"));
    }

    @Test
    public void shouldRefuseTwoPrimaryActionsAtTheirPlaceInTheArray() {
        Expectation[] expectations = deserialize("[{" + REQUEST + ", \"httpResponse\": {}}, {" + REQUEST
            + ", \"httpResponse\": {\"primary\": true}, \"httpError\": {\"dropConnection\": true, \"primary\": true}}]");

        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> ExpectationActionCheck.checkAll(expectations));

        assertThat(refused.getError().getProblems().get(0).getLocation(), is("$[1]"));
        assertThat(refused.getError().getProblems().get(0).getMessage(),
            is("the expectation marks 2 actions \"primary\": true, httpResponse and httpError"));
    }

    @Test
    public void shouldAcceptOneActionOrOneMarkedPrimary() {
        ExpectationActionCheck.checkAll(deserialize("[{" + REQUEST + ", \"httpResponse\": {}}, {" + REQUEST
            + ", \"httpResponse\": {\"primary\": true}, \"httpForward\": {\"host\": \"localhost\"}}]"));
    }
}
