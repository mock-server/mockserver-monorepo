package org.mockserver.mock;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;

public class ExpectationLinterIssueTest {

    private static final String EMOJI = "\uD83D\uDE00";

    @Test
    public void shouldCutALongMessageWithoutSplittingAnEmojiAtTheCut() {
        ExpectationLinter.Issue issue = new ExpectationLinter.Issue(ExpectationLinter.Rule.SHADOWED, "path", "m".repeat(4095) + EMOJI + "tail", null, null);

        assertThat(issue.message, is("m".repeat(4095) + "..."));
    }

    @Test
    public void shouldCutALongAsciiMessageAsBefore() {
        assertThat(new ExpectationLinter.Issue(ExpectationLinter.Rule.SHADOWED, "path", "m".repeat(5000), null, null).message, is("m".repeat(4096) + "..."));
        assertThat(new ExpectationLinter.Issue(ExpectationLinter.Rule.SHADOWED, "path", "m".repeat(4096), null, null).message, is("m".repeat(4096)));
    }
}
