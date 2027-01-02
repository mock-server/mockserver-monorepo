package org.mockserver.log.model;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.fixture.SensitiveValueMatcher;
import org.mockserver.model.HttpRequest;
import org.slf4j.event.Level;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * A raw body quotes a credential as its client escaped it, such as {@code \/} as PHP writes a slash, a backslash-u
 * escape as Python writes non-ASCII, or an XML character reference. The log's scrub reads those escapes, so the
 * credential is masked however its client spelled it.
 */
public class ClientEscapedCredentialRedactionTest {

    private static final String BACKSLASH = "\\";
    private final Configuration redacting = configuration().redactSecretsInLog(true).fixtureBodyRedactFields("password");

    private static String graphqlBody(String escapedPassword) {
        return "{\"query\":\"{ me { id } }\",\"variables\":{\"password\":\"" + escapedPassword + "\"}}";
    }

    private String loggedFound(String rawBody, Configuration configuration) {
        HttpRequest request = request("/graphql").withMethod("POST").withBody(rawBody);
        return new LogEntry().setLogLevel(Level.INFO).setHttpRequest(request)
            .setMessageFormat("graphql match failed expected query:{}found:{}").setArguments("{ me { name } }", rawBody)
            .getMessage(configuration);
    }

    @Test
    public void shouldMaskACredentialWhoseSlashesTheClientEscaped() {
        String message = loggedFound(graphqlBody("b64" + BACKSLASH + "/Secret+Q7x9" + BACKSLASH + "/Z2=="), redacting);

        assertThat(message, not(containsString("Secret+Q7x9")));
        assertThat(message, containsString("\"password\":\"***REDACTED***\""));
    }

    @Test
    public void shouldMaskACredentialWhoseNonAsciiTheClientEscapedInEitherCase() {
        for (String escape : new String[]{"u00e9", "u00E9"}) {
            String message = loggedFound(graphqlBody("S" + BACKSLASH + escape + "cretQ7x9Z2" + BACKSLASH + "u00fc"), redacting);

            assertThat(escape, message, not(containsString("cretQ7x9Z2")));
        }
    }

    @Test
    public void shouldMaskACredentialHoldingASurrogatePairTheClientEscaped() {
        String message = loggedFound(graphqlBody("grin" + BACKSLASH + "ud83d" + BACKSLASH + "ude00Q7x9Z2"), redacting);

        assertThat(message, not(containsString("Q7x9Z2")));
        assertThat(message, not(containsString("ude00")));
    }

    @Test
    public void shouldMaskACredentialTheLineCarriesAsXmlCharacterReferences() {
        HttpRequest request = request("/a").withHeader("Authorization", "SécretQ7x9Z2");
        for (String carried : new String[]{"<p>S&#233;cretQ7x9Z2</p>", "<p>S&#xE9;cretQ7x9Z2</p>", "<p>S&#xe9;cretQ7x9Z2</p>"}) {
            String message = new LogEntry().setLogLevel(Level.INFO).setHttpRequest(request).setMessageFormat("found:{}").setArguments(carried).getMessage(redacting);

            assertThat(carried, message, not(containsString("cretQ7x9Z2")));
            assertThat(carried, message, containsString("<p>***REDACTED***</p>"));
        }
    }

    @Test
    public void shouldLeaveTheLineAsItIsWhenRedactionIsOff() {
        String rawBody = graphqlBody("b64" + BACKSLASH + "/Secret+Q7x9" + BACKSLASH + "/Z2==");

        assertThat(loggedFound(rawBody, configuration().redactSecretsInLog(false).fixtureBodyRedactFields("password")), containsString("b64" + BACKSLASH + "/Secret+Q7x9" + BACKSLASH + "/Z2=="));
    }

    @Test
    public void shouldReplaceOnlyTheEscapedStretchThatSpellsAValue() {
        SensitiveValueMatcher matcher = SensitiveValueMatcher.of(List.of("b64/Secret", "café-Q7x9"));

        assertThat(matcher.scrub("a b64" + BACKSLASH + "/Secret b " + BACKSLASH + "/ c"), is("a ***REDACTED*** b " + BACKSLASH + "/ c"));
        assertThat(matcher.scrub("x caf" + BACKSLASH + "u00E9-Q7x9 y caf&#233;-Q7x9 z"), is("x ***REDACTED*** y ***REDACTED*** z"));
        assertThat(matcher.containsAny("caf" + BACKSLASH + "u00e9-Q7x9"), is(true));
        assertThat("an escaped backslash does not start an escape", matcher.scrub("b64" + BACKSLASH + BACKSLASH + "/Secret"), is("b64" + BACKSLASH + BACKSLASH + "/Secret"));
        assertThat("no escape: the same instance", matcher.scrub("nothing here") == "nothing here", is(true));
    }
}
