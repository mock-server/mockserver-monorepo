package org.mockserver.serialization;

import org.junit.Test;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.error.MockServerFaultException;
import com.fasterxml.jackson.databind.exc.InvalidDefinitionException;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblem;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

public class RejectedBodyProblemsTest {

    private static MockServerError expectationError(String json) {
        return assertThrows(MockServerErrorException.class, () -> new ExpectationSerializer(new MockServerLogger()).deserialize(json)).getError();
    }

    private static MockServerError verificationError(String json) {
        return assertThrows(MockServerErrorException.class, () -> new VerificationSerializer(new MockServerLogger()).deserialize(json)).getError();
    }

    private static MockServerError sequenceError(String json) {
        return assertThrows(MockServerErrorException.class, () -> new VerificationSequenceSerializer(new MockServerLogger()).deserialize(json)).getError();
    }

    @Test
    public void shouldSayWhereANumberIsTooLargeAndWhatTheLargestIs() {
        MockServerError error = expectationError("{\"httpRequest\": {\"path\": \"/a\"}, \"httpResponse\": {}, \"times\": {\"remainingTimes\": 99999999999}}");

        assertThat(error.getMessage(), is("incorrect expectation json format: $.times.remainingTimes: 99999999999 is too large; the largest allowed is 2147483647"));
        SchemaProblem problem = error.getProblems().get(0);
        assertThat(problem.getPointer(), is("/times/remainingTimes"));
        assertThat(problem.getFound(), is("99999999999"));
        assertThat(error.getFix(), is("correct it and send the expectation again"));
    }

    @Test
    public void shouldSayWhereAVerificationCountIsTooLarge() {
        MockServerError error = verificationError("{\"httpRequest\": {\"path\": \"/a\"}, \"times\": {\"atLeast\": 99999999999}}");

        assertThat(error.getMessage(), is("incorrect verification json format: $.times.atLeast: 99999999999 is too large; the largest allowed is 2147483647"));
    }

    @Test
    public void shouldAskForOnlyOneOfRequestOrExpectationId() {
        MockServerError error = verificationError("{\"httpRequest\": {\"path\": \"/a\"}, \"expectationId\": {\"id\": \"x\"}}");

        assertThat(error.getMessage(), is("incorrect verification json format: $: give httpRequest or expectationId, not both"));
    }

    @Test
    public void shouldAskForARequestResponseOrExpectationIdWhenThereIsNone() {
        assertThat(verificationError("{\"times\": {\"atLeast\": 1}}").getMessage(),
            is("incorrect verification json format: $: required field is missing, add exactly one of expectationId, httpRequest or httpResponse"));
        assertThat(sequenceError("{}").getMessage(), containsString("$: required field is missing, add exactly one of"));
    }

    @Test
    public void shouldNotAddAlternativesToASequenceThatIsNotAnObject() {
        MockServerError error = sequenceError("[]");

        assertThat(error.text(), containsString("expected an object"));
        assertThat(error.text(), not(containsString("alternatives")));
    }

    @Test
    public void shouldEndAFormatProblemWithTheValueFound() {
        SchemaProblem problem = RejectedBodyProblems.bindingProblem(com.fasterxml.jackson.databind.exc.InvalidFormatException.from(null, "not a boolean", "yes", Boolean.class));

        assertThat(problem.getMessage(), is("expected true or false, found yes"));
        assertThat(problem.getFound(), is("yes"));
    }

    @Test
    public void shouldTreatAFailureToReadThatIsNotTheCallersMistakeAsAFault() {
        assertThat(RejectedBodyProblems.bindingFailure(org.mockserver.error.ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format", new NullPointerException(), "{}"), instanceOf(MockServerFaultException.class));
        assertThat(RejectedBodyProblems.bindingFailure(org.mockserver.error.ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format", InvalidDefinitionException.from((com.fasterxml.jackson.core.JsonParser) null, "no creator", (com.fasterxml.jackson.databind.JavaType) null), "{}"), instanceOf(MockServerFaultException.class));
        RuntimeException mistake = RejectedBodyProblems.bindingFailure(org.mockserver.error.ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format", new IllegalArgumentException("bad value"), "{}");
        assertThat(mistake, instanceOf(MockServerErrorException.class));
        assertThat(((MockServerErrorException) mistake).getError().getMessage(), is("incorrect expectation json format: it could not be read, because bad value"));
    }
}
