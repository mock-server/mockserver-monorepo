package org.mockserver.log.model;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;
import org.slf4j.event.Level;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * A credential a log line carries escaped, as JSON, for control characters or as XML, is masked as the credential
 * itself is: a schema problem masks the value before it escapes it, and the log's scrub knows the escaped forms.
 */
public class EscapedCredentialRedactionTest {

    // U+0085 and U+202E are escaped in logs, and the quote is escaped in JSON
    private static final String CREDENTIAL = "s3cr\u0085et-\u202ev\"alue-4711";
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"number\"}}}";

    private final Configuration redacting = configuration().redactSecretsInLog(true);

    private static HttpRequest requestCarrying(String credential) {
        return request("/a").withHeader("Authorization", credential).withBody("{\"note\":\"" + credential.replace("\"", "\\\"") + "\"}");
    }

    @Test
    public void shouldScrubACredentialTheLogLineCarriesEscaped() {
        String json = new String(com.fasterxml.jackson.core.io.JsonStringEncoder.getInstance().quoteAsString(CREDENTIAL));
        for (String carried : new String[]{SchemaProblems.quote(CREDENTIAL), json, org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog(CREDENTIAL)}) {
            LogEntry entry = new LogEntry().setLogLevel(Level.INFO).setHttpRequest(requestCarrying(CREDENTIAL)).setMessageFormat("found:{}").setArguments(carried);

            assertThat(carried, entry.getMessage(redacting), not(containsString("alue-4711")));
        }
        String xmlCredential = "s3cr&et-<value>-4711";
        LogEntry xml = new LogEntry().setLogLevel(Level.INFO).setHttpRequest(request("/a").withHeader("Authorization", xmlCredential))
            .setMessageFormat("found:{}").setArguments("<a>s3cr&amp;et-&lt;value&gt;-4711</a>");

        assertThat(xml.getMessage(redacting), not(containsString("-4711")));
    }

    @Test
    public void shouldMaskAFoundCredentialBeforeItIsEscaped() {
        HttpRequest request = requestCarrying(CREDENTIAL);
        JsonSchemaValidator validator = new JsonSchemaValidator(new MockServerLogger(), SCHEMA);

        assertThat(validator.report(request.getBodyAsString(), LogEntry.foundValueRedactor(redacting, request)).text(), is("1 error:\n - $.note: expected a number, found a redacted value"));
        assertThat("redaction off shows it", validator.report(request.getBodyAsString(), LogEntry.foundValueRedactor(configuration().redactSecretsInLog(false), request)).text(), containsString("alue-4711"));
    }
}
