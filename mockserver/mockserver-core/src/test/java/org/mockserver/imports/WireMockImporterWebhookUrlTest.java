package org.mockserver.imports;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * The webhook URL split must accept and split exactly as the regular expression it replaced, while reading each
 * character a bounded number of times.
 */
public class WireMockImporterWebhookUrlTest {

    // the definition the split replaced, kept as the reference for what it must accept and return
    private static final Pattern REFERENCE_URL_PARTS = Pattern.compile("^(https?)://([^/?#]+)([^?#]*)(?:\\?([^#]*))?.*$", Pattern.CASE_INSENSITIVE);

    private static final List<String> EDGE_CASES = List.of(
        "", "h", "http", "http:", "http:/", "http://", "https://", "http://h", "https://h", "HTTP://h", "HtTpS://h", "httpS://h",
        "httpſ://h", "ħttp://h", "ftp://h", "http//h", "http:/h", "https:/h", "httpss://h", " http://h", "http://h ",
        "http:///x", "http://?q", "http://#f", "http://h/", "http://h/p/q", "http://h?", "http://h?a=1&b", "http://h#", "http://h#f",
        "http://h/p?q#f", "http://h/p#f?q", "http://h?q?r#f#g", "http://h:8080/p", "http://user@h/p", "http://h\n/p", "http://h/p\n",
        "http://h?q\n", "http://h#\n", "http://h#f\nx", "http://h#\r", "http://h#\u0085", "http://h#\u2028", "http://h#\u2029",
        "http://h#\r\n", "http://h#f\u000b", "http://h#f\t", "http://h\u2028#f", "http://h?\u0085q#f", "http://[::1]:80/p",
        "https://hooks.example.com:8443/notify?source=wm", "http://audit.svc/log", "http://h/x", "http://☃/☃?☃#☃"
    );

    @Test
    public void splitsWebhookUrlsAsTheReferenceExpressionDoes() {
        for (String url : corpus()) {
            Matcher reference = REFERENCE_URL_PARTS.matcher(url);
            WireMockImporter.WebhookUrl parsed = WireMockImporter.WebhookUrl.parse(url);
            String description = "'" + url + "'";
            if (!reference.matches()) {
                assertThat(description, parsed, nullValue());
            } else {
                assertThat(description, parsed, notNullValue());
                assertThat(description, parsed.secure, is("https".equalsIgnoreCase(reference.group(1))));
                assertThat(description, parsed.host, is(reference.group(2)));
                assertThat(description, parsed.path, is(reference.group(3)));
                assertThat(description, parsed.query, is(reference.group(4)));
            }
        }
    }

    @Test
    public void readsEachCharacterOfALongWebhookUrlABoundedNumberOfTimes() {
        String run = "a".repeat(1_048_576);
        for (String url : List.of(
            "http://" + run + "#\nx",
            "http://" + run + "?" + run + "#\nx",
            "http://" + run + "/" + run + "?" + run + "#f\u2028",
            "https://" + run + "?" + run,
            "http://" + "\n".repeat(1_048_576) + "#\n",
            "http://" + "?".repeat(1_048_576),
            "http://h" + "#".repeat(1_048_576)
        )) {
            CountingText counting = new CountingText(url, 3L * url.length());
            WireMockImporter.WebhookUrl.parse(counting);
            assertThat(counting.reads, lessThanOrEqualTo(3L * url.length()));
        }
    }

    @Test(timeout = 60_000)
    public void importsAStubWithALongWebhookUrlPromptly() {
        String host = "a".repeat(262_144);
        String stub = "{ \"request\": { \"urlPath\": \"/x\" }, \"response\": { \"status\": 200 },"
            + " \"postServeActions\": [ { \"name\": \"webhook\", \"parameters\": { \"url\": \"http://" + host + "?" + host + "#\\nx\" } } ] }";
        ImportResult result = new WireMockImporter().importExpectations(stub);
        assertThat(result.getExpectations().get(0).getAfterActions(), nullValue());
        assertThat(result.getWarnings().stream().map(ImportWarning::getConstruct).toList(), contains("postServeActions.webhook"));
    }

    private static List<String> corpus() {
        List<String> corpus = new ArrayList<>(EDGE_CASES);
        List<String> prefixes = Arrays.asList("", "http://", "https://", "HTTP://", "hTtPs://", "http:/", "httpſ://");
        String[] tokens = {"a", "h", ".", ":", "/", "//", "?", "#", "&", "=", "@", "[", "]", " ", "\t", "\n", "\r", "\u0085", "\u2028", "\u2029", "\u000b", "☃", "s", "://"};
        Random random = new Random(20_261_228L);
        for (int i = 0; i < 50_000; i++) {
            StringBuilder url = new StringBuilder(prefixes.get(random.nextInt(prefixes.size())));
            int length = random.nextInt(12);
            for (int j = 0; j < length; j++) {
                url.append(tokens[random.nextInt(tokens.length)]);
            }
            corpus.add(url.toString());
        }
        return corpus;
    }
}
