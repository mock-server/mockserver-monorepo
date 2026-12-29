package org.mockserver.openapi;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;

public class OpenAPIValidationErrorsTest {

    private static final String EMOJI = "\uD83D\uDE00";

    @Test
    public void shouldBoundACauseWithoutSplittingAnEmojiAtTheCut() {
        String cause = "c".repeat(OpenAPIValidationErrors.MAX_CAUSE_LENGTH - 1) + EMOJI + "d".repeat(10);

        assertThat(OpenAPIValidationErrors.boundedSingleLine(cause), is("c".repeat(OpenAPIValidationErrors.MAX_CAUSE_LENGTH - 1) + "..."));
    }

    @Test
    public void shouldBoundALongAsciiCauseAsBefore() {
        assertThat(OpenAPIValidationErrors.boundedSingleLine("c".repeat(300)), is("c".repeat(OpenAPIValidationErrors.MAX_CAUSE_LENGTH) + "..."));
        assertThat(OpenAPIValidationErrors.boundedSingleLine("c".repeat(OpenAPIValidationErrors.MAX_CAUSE_LENGTH)), is("c".repeat(OpenAPIValidationErrors.MAX_CAUSE_LENGTH)));
    }
}
