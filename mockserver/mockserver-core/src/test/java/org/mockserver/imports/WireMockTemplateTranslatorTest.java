package org.mockserver.imports;

import org.junit.Test;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

public class WireMockTemplateTranslatorTest {

    private static final WireMockTemplateTranslator.PathContext NO_PATH = new WireMockTemplateTranslator.PathContext(null, false);
    private static final WireMockTemplateTranslator.PathContext PATH_TEMPLATE = new WireMockTemplateTranslator.PathContext(null, true);

    private static WireMockTemplateTranslator.PathContext exactPath(String path) {
        return new WireMockTemplateTranslator.PathContext(path, false);
    }

    private static final class Case {
        final String text;
        final WireMockTemplateTranslator.PathContext pathContext;

        Case(String text, WireMockTemplateTranslator.PathContext pathContext) {
            this.text = text;
            this.pathContext = pathContext;
        }

        @Override
        public String toString() {
            return "'" + text + "' with exact path " + pathContext.exactPath + " (path template " + pathContext.pathTemplate + ")";
        }
    }

    private static final List<Case> CASES = List.of(
        new Case("", NO_PATH),
        new Case("plain text", NO_PATH),
        new Case("quote \" backslash \\ newline \n tab \t control \u0001 snowman ☃", NO_PATH),
        new Case("{{request.method}} {{request.path}} {{request.body}}", NO_PATH),
        new Case("{{request.query.a}} {{request.query.a.[1]}} {{request.headers.X-Id}} {{request.cookies.c}}", NO_PATH),
        new Case("{{ request.query.a }}", NO_PATH),
        new Case("{{request.path.0}}/{{request.path.1}}", exactPath("/users/42")),
        new Case("{{request.pathSegments.[1]}} and {{request.pathSegments.1}}", exactPath("/users/42")),
        new Case("\"{{request.path.0}}\"", exactPath("/a\"b\\c")),
        new Case("{{request.path.1}}", exactPath("/a//b")),
        new Case("{{request.path.1}}", exactPath("/users/{id}")),
        new Case("{{request.path.9}}", exactPath("/users/42")),
        new Case("{{request.path.99999}}", exactPath("/users/42")),
        new Case("{{request.path.0}}", NO_PATH),
        new Case("{{request.path.id}}", PATH_TEMPLATE),
        new Case("{{request.path.id}}", NO_PATH),
        new Case("{{{request.path}}} {{{request.path.0}}}", exactPath("/users/42")),
        new Case("{{now}} {{#if x}}y{{/if}} {{jsonPath request.body '$.a'}} {{request.}}", NO_PATH),
        new Case("{{request.path", exactPath("/users/42")),
        new Case("{{ {{request.path.0}} }} {{", exactPath("/users/42")),
        new Case("{{request.path.0}}".repeat(20) + " tail \"", exactPath("/" + "s".repeat(300)))
    );

    @Test
    public void measuresTheJsonLengthOfTheTranslationWithoutBuildingIt() {
        for (Case c : CASES) {
            assertThat(c.toString(), WireMockTemplateTranslator.mustacheJsonLength(c.text, c.pathContext, Long.MAX_VALUE), is(translatedJsonLength(c)));
        }
    }

    @Test
    public void measuresOneTextForAnyPathFromItsLengthProfile() {
        for (Case c : CASES) {
            assertThat(c.toString(), WireMockTemplateTranslator.lengthProfile(c.text).jsonLength(c.pathContext), is(translatedJsonLength(c)));
        }
        WireMockTemplateTranslator.LengthProfile profile = WireMockTemplateTranslator.lengthProfile("{{request.path.0}} {{request.path.id}} {{request.path.1}}");
        for (WireMockTemplateTranslator.PathContext pathContext : List.of(NO_PATH, PATH_TEMPLATE, exactPath("/a/b"), exactPath("/" + "s".repeat(500)), exactPath("/x/{y}"))) {
            assertThat(profile.jsonLength(pathContext), is(translatedJsonLength(new Case("{{request.path.0}} {{request.path.id}} {{request.path.1}}", pathContext))));
        }
    }

    @Test
    public void countsInFullUpToTheLimitAndReportsMoreThanTheLimitPastIt() {
        for (Case c : CASES) {
            long length = translatedJsonLength(c);
            assertThat(c + " at the limit", WireMockTemplateTranslator.mustacheJsonLength(c.text, c.pathContext, length), is(length));
            assertThat(c + " under the limit", WireMockTemplateTranslator.mustacheJsonLength(c.text, c.pathContext, length + 1), is(length));
            if (length > 0) {
                assertThat(c + " over the limit", WireMockTemplateTranslator.mustacheJsonLength(c.text, c.pathContext, length - 1), greaterThan(length - 1));
            }
        }
    }

    private static long translatedJsonLength(Case c) {
        String translated = WireMockTemplateTranslator.toMustache(c.text, c.pathContext).text;
        return WireMockTemplateTranslator.jsonStringLength(translated, 0, translated.length());
    }
}
