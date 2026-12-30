package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Cookie;
import org.mockserver.model.Header;
import org.mockserver.model.Headers;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.KeyMatchStyle;
import org.mockserver.model.Parameter;
import org.mockserver.model.RequestDefinition;
import org.mockserver.validator.SchemaProblem;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.matchers.MatchDifference.Field.BODY;
import static org.mockserver.matchers.MatchDifference.Field.COOKIES;
import static org.mockserver.matchers.MatchDifference.Field.HEADERS;
import static org.mockserver.matchers.MatchDifference.Field.QUERY_PARAMETERS;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.string;

/**
 * What a match difference says when a header, parameter, cookie or body fails its schema: one difference per failing
 * value, located under its name, with the value quoted or hidden, and the schema shortened.
 */
public class SchemaValueDifferenceTest {

    private static final MockServerLogger LOGGER = new MockServerLogger();

    @Test
    public void shouldReportAHeaderValueOnceUnderItsName() {
        MatchDifference context = differences(
            request("/p").withHeader(Header.header(string("X-Count"), schemaString("{\"type\":\"integer\"}"))),
            request("/p").withHeader("X-Count", "zero")
        );

        assertThat(context.getDifferences(HEADERS), is(List.of("  schema match failed because:" + NEW_LINE + NEW_LINE +
            "    1 error:" + NEW_LINE +
            "     - X-Count: expected an integer, found \"zero\"" + NEW_LINE + NEW_LINE +
            "   schema:" + NEW_LINE + NEW_LINE +
            "    {\"type\":\"integer\"}" + NEW_LINE)));
        SchemaProblem problem = context.getSchemaProblems(HEADERS).get(0);
        assertThat(problem.getLocation(), is("X-Count"));
        assertThat(problem.getFound(), is("\"zero\""));
    }

    @Test
    public void shouldReportAQueryParameterOnceUnderItsName() {
        MatchDifference context = differences(
            request("/p").withQueryStringParameter(Parameter.param(string("n"), schemaString("{\"type\":\"integer\",\"minimum\":5}"))),
            request("/p").withQueryStringParameter("n", "3")
        );

        assertThat(context.getDifferences(QUERY_PARAMETERS).size(), is(1));
        assertThat(context.getDifferences(QUERY_PARAMETERS).get(0), containsString(" - n: must be at least 5, found 3"));
    }

    @Test
    public void shouldHideTheValueOfACredentialHeaderAndOfACookie() {
        MatchDifference headers = differences(
            request("/p").withHeader(Header.header(string("Authorization"), schemaString("{\"type\":\"string\",\"pattern\":\"^Bearer \"}"))),
            request("/p").withHeader("Authorization", "Basic s3cr3t")
        );
        MatchDifference cookies = differences(
            request("/p").withCookie(Cookie.cookie(string("sid"), schemaString("{\"type\":\"integer\"}"))),
            request("/p").withCookie("sid", "s3cr3t")
        );

        assertThat(headers.getDifferences(HEADERS).get(0), containsString(" - Authorization: does not match the pattern ^Bearer , found a redacted value"));
        assertThat(headers.getDifferences(HEADERS).get(0), not(containsString("s3cr3t")));
        assertThat(cookies.getDifferences(COOKIES).size(), is(1));
        assertThat(cookies.getDifferences(COOKIES).get(0), containsString(" - sid: expected an integer, found a redacted value"));
        assertThat(cookies.getDifferences(COOKIES).get(0), not(containsString("s3cr3t")));
    }

    @Test
    public void shouldReportAMatchingKeyHeaderValueOnceUnderItsNameAndHideACredential() {
        MatchDifference credential = differences(
            request("/p").withHeaders(new Headers(Header.header(string("Authorization"), schemaString("{\"type\":\"string\",\"pattern\":\"^Bearer \"}"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)),
            request("/p").withHeader("Authorization", "Basic s3cr3tvalue123")
        );
        MatchDifference count = differences(
            request("/p").withHeaders(new Headers(Header.header(string("X-Count"), schemaString("{\"type\":\"integer\"}"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)),
            request("/p").withHeader("X-Count", "zero")
        );

        assertThat(credential.getDifferences(HEADERS).size(), is(1));
        assertThat(credential.getDifferences(HEADERS).get(0), containsString(" - Authorization: does not match the pattern ^Bearer , found a redacted value"));
        assertThat(credential.getDifferences(HEADERS).get(0), not(containsString("s3cr3t")));
        assertThat(count.getDifferences(HEADERS).size(), is(1));
        assertThat(count.getDifferences(HEADERS).get(0), containsString(" - X-Count: expected an integer, found \"zero\""));
    }

    @Test
    public void shouldNameAHeaderWhoseValueMatchesANegatedSchema() {
        MatchDifference context = differences(
            request("/p").withHeader(Header.header(string("X-Count"), schemaString("{\"type\":\"integer\"}", true))),
            request("/p").withHeader("X-Count", "5")
        );

        assertThat(context.getDifferences(HEADERS).size(), is(1));
        assertThat(context.getDifferences(HEADERS).get(0), containsString(" - X-Count: matches the schema, which the expectation negates"));
        assertThat(context.getSchemaProblems(HEADERS).get(0).getKind(), is(SchemaProblem.Kind.NOT));
    }

    @Test
    public void shouldNotRepeatTheBodyOrTheWholeSchema() {
        String description = "d".repeat(500);
        MatchDifference context = differences(
            request("/p").withBody(jsonSchema("{\"type\":\"object\",\"description\":\"" + description + "\",\"properties\":{\"id\":{\"type\":\"integer\"}}}")),
            request("/p").withBody("{\"id\":\"x\",\"padding\":\"" + "p".repeat(500) + "\"}")
        );

        String difference = context.getDifferences(BODY).get(0);
        assertThat(difference, containsString(" - $.id: expected an integer, found \"x\""));
        assertThat(difference, not(containsString("p".repeat(500))));
        assertThat(difference, not(containsString(description)));
        assertThat(difference, containsString("characters)"));
    }

    @Test
    public void shouldSayABodyThatIsNotJsonIsNotJson() {
        MatchDifference context = differences(
            request("/p").withBody(jsonSchema("{\"type\":\"object\"}")),
            request("/p").withBody("{\"id\"")
        );

        assertThat(context.getDifferences(BODY).get(0), containsString(" - not valid JSON at line 1, column 6: it ends before it is complete"));
        assertThat(MismatchRemediation.allHints(context.getAllDifferences(), context::getSchemaProblems).get(BODY),
            is("request body is not valid JSON, so it cannot match the expected JSON schema"));
    }

    private static MatchDifference differences(RequestDefinition expected, HttpRequest actual) {
        HttpRequestMatcher matcher = new MatcherBuilder(Configuration.configuration(), LOGGER).transformsToMatcher(expected);
        MatchDifference context = new MatchDifference(true, actual).collectAllDifferences();
        assertThat(matcher.matches(context, actual), is(false));
        return context;
    }
}
