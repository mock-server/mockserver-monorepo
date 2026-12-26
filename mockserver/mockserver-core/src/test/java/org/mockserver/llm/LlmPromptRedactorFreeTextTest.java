package org.mockserver.llm;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

public class LlmPromptRedactorFreeTextTest {

    private final LlmPromptRedactor redactor = new LlmPromptRedactor(null);

    @Test
    public void masksAnAuthorizationCodeInACallbackUrl() {
        String redacted = redactor.redactFreeText("[login] returned to https://app.example.com/callback?code=Zq81LmP0aXk&state=af0ifjsldkj");

        assertThat(redacted, not(containsString("Zq81LmP0aXk")));
        assertThat(redacted, containsString("state=af0ifjsldkj"));
    }

    @Test
    public void masksAnAuthorizationCodeBesideAnOAuthFieldInAnIncompleteDocument() {
        String redacted = redactor.redactFreeText("{\"state\": \"af0ifjsldkj\", \"code\": \"Zq81LmP0aXk\", \"next\": ");

        assertThat(redacted, not(containsString("Zq81LmP0aXk")));
        assertThat(redacted, containsString("af0ifjsldkj"));
    }

    @Test
    public void keepsACodeFieldThatIsNotBesideAnOAuthField() {
        assertThat(redactor.redactFreeText("{\"country\": {\"code\": \"GB\"}, \"next\": "), containsString("\"GB\""));
    }

    @Test
    public void withholdsAnIncompleteDocumentWhoseCredentialFieldHoldsANumber() {
        assertThat(redactor.redactFreeText("{\"password\": 84213377, \"next\": "), nullValue());
    }

    @Test
    public void withholdsAnIncompleteDocumentWhoseCredentialFieldHoldsAnObject() {
        assertThat(redactor.redactFreeText("{\"client_secret\": {\"value\": \"Kd93mZ0q\"}, \"next\": "), nullValue());
    }

    @Test
    public void withholdsAnIncompleteDocumentWhoseCredentialFieldHoldsAnArray() {
        assertThat(redactor.redactFreeText("{\"api_key\": [\"Kd93mZ0q\"], \"next\": "), nullValue());
    }

    @Test
    public void withholdsAnIncompleteDocumentWhoseAuthorizationCodeIsNotAString() {
        assertThat(redactor.redactFreeText("{\"state\": \"af0ifjsldkj\", \"code\": 84213377, \"next\": "), nullValue());
    }

    @Test
    public void stillRedactsACredentialStringInAnIncompleteDocument() {
        String redacted = redactor.redactFreeText("{\"password\": \"Kd93mZ0q\", \"next\": ");

        assertThat(redacted, not(containsString("Kd93mZ0q")));
        assertThat(redacted, containsString("\"next\""));
    }

    @Test
    public void masksACredentialQuotedAsJsonInsideOtherTextWithoutWithholdingIt() {
        String redacted = redactor.redactFreeText("Config: {\"password\": \"Kd93mZ0q\", \"user\": {\"type\": \"string\"}} thanks");

        assertThat(redacted, not(containsString("Kd93mZ0q")));
        assertThat(redacted, containsString("thanks"));
        assertThat(redactor.redactFreeText("Config: {\"token\": {\"type\": \"string\"}} thanks"), nullValue());
    }

    @Test
    public void masksASingleQuotedOrBareCredentialKeyInAnIncompleteDocument() {
        String[] documents = {
            "{'password': 'Kd93\\'mZ0qTail', 'next': ",
            "{password: \"Kd93mZ0qTail\", next: ",
            "{api_key: 'Kd93mZ0qTail', next: "
        };
        for (String document : documents) {
            assertThat(document, redactor.redactFreeText(document), not(containsString("mZ0qTail")));
        }
    }

    @Test
    public void withholdsAnIncompleteDocumentWhoseSingleQuotedOrBareCredentialIsNotAString() {
        assertThat(redactor.redactFreeText("{password: 84213377, next: "), nullValue());
        assertThat(redactor.redactFreeText("{'api_key': ['Kd93mZ0q'], 'next': "), nullValue());
        assertThat(redactor.redactFreeText("{token:"), nullValue());
    }

    @Test
    public void masksASingleQuotedCredentialInsideOtherTextWithoutWithholdingIt() {
        String redacted = redactor.redactFreeText("Config: {'password': 'Kd93mZ0q', token: {type: 'string'}} thanks");

        assertThat(redacted, not(containsString("Kd93mZ0q")));
        assertThat(redacted, containsString("thanks"));
    }

    @Test
    public void keepsProseThatOpensWithABracket() {
        String prose = "[INST] What is a token: give one example [/INST]";

        assertThat(redactor.redactFreeText(prose), is(prose));
    }

    @Test
    public void keepsProseThatOpensWithANumberedCitationOrFootnote() {
        String[] prose = {
            "[1] the secret: 123 is the number you want",
            "[1] Citation list\n[2] another secret: value here",
            "[12] See also: the token: section",
            "[1][2] text about the password: rules",
            "[^1] footnote on the token: limit"
        };
        for (String text : prose) {
            assertThat(text, redactor.redactFreeText(text), is(text));
        }
    }

    @Test
    public void withholdsAnIncompleteArrayThatOpensWithANumber() {
        String[] documents = {
            "[1, {\"password\": 84213377, \"next\": ",
            "[ 1 , {\"password\": 84213377, \"next\": ",
            "[1,{\"password\": 84213377, \"next\": ",
            "[-1.5e3, {token: {value: 'Kd93mZ0q'}}, ",
            "[.5, {'api_key': ['Kd93mZ0q']}, "
        };
        for (String document : documents) {
            assertThat(document, redactor.redactFreeText(document), nullValue());
        }
        assertThat(redactor.redactFreeText("[1]"), is("[1]"));
    }

    @Test
    public void withholdsJsonWhoseCredentialIsNotAStringWhereverItSitsInTheText() {
        String[] json = {
            "{\"token\": 84213377}",
            ": {\"apiKey\": 84213377}",
            "{\"password\": 84213377}",
            "\n{\"password\": 84213377}",
            "[{\"password\":84213377}",
            " {\"password\": {\"nested\":84213377}}",
            " {\"password\": [84213377,2,3]}",
            " {\"password\": true}"
        };
        List<String> sent = new ArrayList<>();
        for (String document : json) {
            for (String text : List.of("[1]" + document, "See [1]. Config: " + document + " for the setup")) {
                if (redactor.redactFreeText(text) != null) {
                    sent.add(text);
                }
            }
        }
        for (String text : List.of(
            "Config: {'password': 84213377} for the setup",
            "Config: {\"password\" /* note */ : \"Kd93mZ0q\"} for the setup",
            "Config: {\"password\"\n: 84213377} for the setup",
            "Config: {\\\"password\\\": 84213377} for the setup"
        )) {
            if (redactor.redactFreeText(text) != null) {
                sent.add(text);
            }
        }
        assertThat(sent, empty());
    }

    @Test
    public void masksAQuotedStringCredentialInProse() {
        assertThat(redactor.redactFreeText("[1] Use {\"token\": \"Kd93mZ0q\"} for the call"),
            is("[1] Use {\"token\": \"***REDACTED***\"} for the call"));
    }

    @Test
    public void keepsTextThatFollowsAParseableJsonPrefix() {
        assertThat(redactor.redactFreeText("[1] Summarise the attached report"), is("[1] Summarise the attached report"));
    }

    @Test
    public void masksTheEscapesInACredentialValueOfAnIncompleteDocument() {
        String redacted = redactor.redactFreeText("{\"password\": \"Kd93\\\"mZ0qTail\", \"next\": ");

        assertThat(redacted, not(containsString("mZ0qTail")));
    }

    @Test(timeout = 120_000)
    public void redactsIncompleteDocumentsWithinATimeBound() {
        String[] leads = {"{", "[", "{\"", "[\"", "{\"password\":", "{\"password\": \"", "Config: {\"password\": \"",
            "{'", "{'password':", "{'password': '", "{password:", "{password: '", "Config: {password: '"};
        String[] units = {"password:", "'password':", "\"password\":", "password: '", "'password': '", "{password", "'"};
        List<String> inputs = new ArrayList<>();
        for (String lead : leads) {
            inputs.add(lead + "\\".repeat(200_000));
        }
        for (String unit : units) {
            inputs.add("{" + unit.repeat(200_000 / unit.length()));
            inputs.add("a " + unit.repeat(200_000 / unit.length()));
        }
        for (int i = 0; i < inputs.size(); i++) {
            String input = inputs.get(i);
            long started = System.nanoTime();
            redactor.redactFreeText(input);
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertThat("input " + i + " took " + elapsedMillis + " ms", elapsedMillis, lessThan(2_000L));
        }
    }
}
