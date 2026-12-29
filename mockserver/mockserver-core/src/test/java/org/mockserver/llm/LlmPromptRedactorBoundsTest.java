package org.mockserver.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;

/**
 * Redaction input is bounded in cost: redacting a body takes time linear in its length, and what is
 * redacted is the same as the straightforward form of each rule.
 */
public class LlmPromptRedactorBoundsTest {

    private static final String REDACTED = "***REDACTED***";

    // The straightforward form of the JWT and URL-userinfo rules; the production patterns must agree with them.
    private static final Pattern REFERENCE_JWT = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*");
    private static final Pattern REFERENCE_URL_USERINFO = Pattern.compile("(?i)([a-z][a-z0-9+.-]*://)([^/?#\\s@]+)@");

    private static final String JWT = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIn0"
        + ".SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";

    private static final List<String> REALISTIC_PROMPTS = List.of(
        "Summarise the following support ticket in two sentences. The customer says the export button does nothing.",
        "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"What is the capital of France?\"}]}",
        "{\"note\":\"bearer " + JWT + " here\",\"user\":\"bob\"}",
        "Authorization: Bearer " + JWT,
        "id_token=" + JWT + "&state=af0ifjsldkj",
        "Connect with DATABASE_URL=postgres://app_user:s3cr3t-pw@db.internal:5432/orders?sslmode=require",
        "Clone git+ssh://git@github.com/example/repo.git then run make",
        "redis://:password123@cache.example.com:6379/0 and amqp://guest:guest@rabbit/",
        "HTTPS://Admin:P%40ssw0rd@Internal.Example.COM/v1/resource",
        "svn+ssh://builder@svn.example.org/trunk and s3.v2-x://key:secret@bucket/path",
        "9x-scheme://user:pw@host and 1.2.3://no-letter-run@host",
        "Contact me at alice@example.com or via mailto:bob@example.com",
        "Use http://[::1]:8080/health and http://localhost:1080/mockserver/status",
        "Version 1.2.3-rc.4 of lib.example.core was released; see docs.example.com/release-notes.",
        "def handler(event):\n    url = \"https://user:pa:ss@api.example.com/x\"\n    return requests.get(url, timeout=5)\n",
        "2026-12-24T10:15:30.123Z ERROR c.e.Service - call to https://svc:tok@upstream/orders failed: 503",
        "java.lang.IllegalStateException: boom\n\tat com.example.Foo.bar(Foo.java:42)\n\tat com.example.Main.main(Main.java:7)",
        "The token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0. has an empty signature, xeyJabc.def.ghi is prefixed",
        "Four segments eyJa.b.c.d and two eyJa.b and none eyJ. here",
        "Base64 blob: iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==",
        "Markdown: [docs](https://user@docs.example.com/guide#install) and `curl -u a:b https://h/`",
        "password=hunter2&username=alice&remember=true",
        "Unicode text: café naïve 東京 — résumé ✓ and https://ü:ß@example.de/",
        "multi\nline\r\nprompt with\ttabs and ftp://anon:me@ftp.example.com/pub @ end",
        "{\"tools\":[{\"type\":\"function\",\"name\":\"get_weather\",\"parameters\":{\"type\":\"object\"}}],\"input\":\"weather in Paris?\"}"
    );

    private final LlmPromptRedactor redactor = new LlmPromptRedactor(null);

    private static String referenceMaskJwts(String value) {
        return REFERENCE_JWT.matcher(value).replaceAll(Matcher.quoteReplacement(REDACTED));
    }

    private static String referenceMaskUrlUserInfo(String value) {
        return REFERENCE_URL_USERINFO.matcher(value).replaceAll("$1" + Matcher.quoteReplacement(REDACTED) + "@");
    }

    private void assertSameAsReference(String input) {
        assertThat("JWT masking of [" + input + "]", LlmPromptRedactor.maskJwts(input), is(referenceMaskJwts(input)));
        assertThat("URL userinfo masking of [" + input + "]", redactor.maskUrlUserInfo(input), is(referenceMaskUrlUserInfo(input)));
    }

    @Test
    public void shouldRedactRealisticPromptsExactlyAsTheReferenceRules() {
        for (String prompt : REALISTIC_PROMPTS) {
            assertSameAsReference(prompt);
            for (String other : REALISTIC_PROMPTS) {
                assertSameAsReference(prompt + other);
                assertSameAsReference(prompt + " " + other);
            }
        }
    }

    @Test
    public void shouldRedactGeneratedTextExactlyAsTheReferenceRules() {
        Random random = new Random(20261224L);
        String alphabet = "aeyJzZ09_-.:/@?#+A1 \t";
        List<String> fragments = new ArrayList<>(REALISTIC_PROMPTS);
        fragments.add("eyJ");
        fragments.add("://");
        for (int i = 0; i < 50_000; i++) {
            StringBuilder text = new StringBuilder();
            int length = random.nextInt(40);
            for (int c = 0; c < length; c++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            for (int f = random.nextInt(3); f > 0; f--) {
                String fragment = fragments.get(random.nextInt(fragments.size()));
                int start = random.nextInt(fragment.length());
                text.insert(random.nextInt(text.length() + 1), fragment, start, Math.min(fragment.length(), start + 1 + random.nextInt(12)));
            }
            assertSameAsReference(text.toString());
        }
    }

    @Test
    public void shouldStillRedactTheCredentialsInRealisticPrompts() {
        String body = String.join("\n", REALISTIC_PROMPTS);

        String redacted = redactor.redactText(body);

        assertThat(redacted, not(containsString(JWT)));
        assertThat(redacted, not(containsString("s3cr3t-pw")));
        assertThat(redacted, not(containsString("P%40ssw0rd")));
        assertThat(redacted, not(containsString("password123")));
        assertThat(redacted, not(containsString("hunter2")));
        assertThat(redacted, containsString("postgres://" + REDACTED + "@db.internal:5432/orders"));
        assertThat(redacted, containsString("9x-scheme://" + REDACTED + "@host"));
        assertThat(redacted, containsString("x" + REDACTED + " is prefixed"));
        assertThat(redacted, containsString("Version 1.2.3-rc.4 of lib.example.core"));
        assertThat(redacted, containsString("alice@example.com"));
    }

    @Test
    public void shouldRedactLargeBodiesInTimeLinearInTheirLength() throws Exception {
        int bodyLength = 32 * 1024;
        long budgetMillis = 1_000;
        Set<String> units = new LinkedHashSet<>();
        for (String prompt : REALISTIC_PROMPTS) {
            String[] words = prompt.split("[\\s.]+");
            for (int w = 0; w < Math.min(5, words.length); w++) {
                if (!words[w].isEmpty()) {
                    units.add(words[w]);
                }
            }
        }
        for (char c = ' '; c <= '~'; c++) {
            units.add(String.valueOf(c));
        }
        ObjectMapper objectMapper = new ObjectMapper();
        for (String unit : units) {
            StringBuilder body = new StringBuilder(bodyLength + unit.length());
            while (body.length() < bodyLength) {
                body.append(unit);
            }
            String text = body.toString();
            String json = objectMapper.writeValueAsString(java.util.Map.of("content", text));
            for (String input : new String[]{text, json}) {
                long start = System.nanoTime();
                redactor.redactText(input);
                redactor.maskPath(input);
                redactor.maskDriftValue("note", input);
                long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
                assertThat("redaction of a " + input.length() + " character body built from [" + unit + "] took " + elapsedMillis + "ms",
                    elapsedMillis, lessThan(budgetMillis));
            }
        }
    }

    @Test
    public void shouldTruncateAPromptBodyWithoutSplittingAnEmojiAtTheCut() {
        String body = "a".repeat(1999) + "\uD83D\uDE00" + "b".repeat(10);

        String redacted = redactor.redactBodyForPrompt(request().withBody(body)).orElseThrow();

        assertThat(redacted, is("a".repeat(1999) + "...[truncated]"));
    }

    @Test
    public void shouldTruncateALongAsciiPromptBodyAsBefore() {
        String redacted = redactor.redactBodyForPrompt(request().withBody("a".repeat(2010))).orElseThrow();

        assertThat(redacted, is("a".repeat(2000) + "...[truncated]"));
    }
}
