package org.mockserver.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockserver.log.model.LogEntry;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.mockserver.configuration.Configuration.configuration;

public class ForwardFailureExplainerTest {

    private static final String EMOJI = "\uD83D\uDE00";

    @Test
    public void shouldCutALongReasonWithoutSplittingAnEmojiAtTheCut() {
        String reason = "r".repeat(ForwardFailureExplainer.MAX_REASON_CHARS - 1) + EMOJI + "s".repeat(10);

        ObjectNode node = ForwardFailureExplainer.describeFailure(new ObjectMapper().createObjectNode(), new LogEntry().setArguments("request", reason), configuration());

        assertThat(node.path("reason").asText(), is("r".repeat(ForwardFailureExplainer.MAX_REASON_CHARS - 1)));
        assertThat(node.path("reasonTruncated").asBoolean(), is(true));
    }

    @Test
    public void shouldCutALongAsciiReasonAsBefore() {
        ObjectNode node = ForwardFailureExplainer.describeFailure(new ObjectMapper().createObjectNode(), new LogEntry().setArguments("request", "r".repeat(5000)), configuration());

        assertThat(node.path("reason").asText(), is("r".repeat(ForwardFailureExplainer.MAX_REASON_CHARS)));
    }
}
