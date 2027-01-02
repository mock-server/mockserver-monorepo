package org.mockserver.error;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.ConfigurationDTO;
import org.mockserver.validator.SchemaProblem;

import java.util.Arrays;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.model.HttpRequest.request;

public class RequestErrorsTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();

    public static class Limits {
        public int maxHits;
        public boolean enabled;
    }

    @Test
    public void shouldGiveAPointerOnlyForASimpleLocation() {
        assertThat(RequestErrors.pointer("$.httpRequests[1].body"), is("/httpRequests/1/body"));
        assertThat(RequestErrors.pointer("$.a['b c']"), is(nullValue()));
        assertThat(RequestErrors.pointer("$.httpRequest.headers[\"X-Id\"]"), is(nullValue()));
    }

    @Test
    public void shouldRefuseAnUnknownSettingNamingTheClosestOne() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () ->
            RequestErrors.read(OBJECT_MAPPER, "{\"logLevle\": \"DEBUG\"}", ConfigurationDTO.class, ErrorKind.INVALID_SETTING, ErrorKind.UNKNOWN_SETTING, "invalid configuration"));

        MockServerError error = refused.getError();
        assertThat(error.getKind(), is(ErrorKind.UNKNOWN_SETTING));
        assertThat(error.getStatus(), is(400));
        SchemaProblem problem = error.getProblems().get(0);
        assertThat(problem.getLocation(), is("$.logLevle"));
        assertThat(problem.getHint(), is("did you mean \"logLevel\"?"));
    }

    @Test
    public void shouldSayAStartupOnlySettingCanBeSetOnlyAtStartupAndHow() {
        for (String[] given : new String[][]{
            {"serverPort", "serverPort is read only at startup; set it with -Dmockserver.serverPort or MOCKSERVER_SERVER_PORT"},
            {"mockserver.serverPort", "serverPort is read only at startup; set it with -Dmockserver.serverPort or MOCKSERVER_SERVER_PORT"},
            {"propertyFile", "propertyFile is read only at startup; set it with -Dmockserver.propertyFile or MOCKSERVER_PROPERTY_FILE"},
            {"mockserver.maxExpectations", "send it as \"maxExpectations\", without the mockserver. prefix"},
            {"logLevle", "did you mean \"logLevel\"?"},
            {"notASettingAtAll", "remove it; the fields allowed here are listed in the REST API specification"}
        }) {
            MockServerErrorException refused = assertThrows(MockServerErrorException.class, () ->
                RequestErrors.read(OBJECT_MAPPER, "{\"" + given[0] + "\": 1090}", ConfigurationDTO.class, ErrorKind.INVALID_SETTING, ErrorKind.UNKNOWN_SETTING, "invalid configuration",
                    RequestErrors::configurationFieldHint));

            SchemaProblem problem = refused.getError().getProblems().get(0);
            assertThat(given[0], refused.getError().getKind(), is(ErrorKind.UNKNOWN_SETTING));
            assertThat(given[0], problem.getLocation(), is(RequestErrors.child("$", given[0])));
            assertThat(given[0], problem.getHint(), is(given[1]));
        }
    }

    @Test
    public void shouldReadAKnownSetting() {
        ConfigurationDTO read = RequestErrors.read(OBJECT_MAPPER, "{\"logLevel\": \"DEBUG\"}", ConfigurationDTO.class, ErrorKind.INVALID_SETTING, ErrorKind.UNKNOWN_SETTING, "invalid configuration");

        assertThat(read, notNullValue());
    }

    @Test
    public void shouldTranslateAWrongTypeWithoutJacksonsWords() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () ->
            RequestErrors.read(OBJECT_MAPPER, "{\"maxHits\": \"lots\"}", Limits.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid limits"));

        String text = refused.getError().text();
        assertThat(text, containsString("$.maxHits"));
        assertThat(text, containsString("expected an integer"));
        assertThat(text, not(containsString("java.")));
        assertThat(text, not(containsString("Cannot deserialize")));
    }

    @Test
    public void shouldRefuseAnEmptyBodyAndOneThatIsNotJson() {
        assertThat(assertThrows(MockServerErrorException.class, () -> RequestErrors.readJson(" ")).getError().getKind(), is(ErrorKind.INVALID_REQUEST));
        assertThat(assertThrows(MockServerErrorException.class, () -> RequestErrors.readJson("{\"a\": ")).getError().getKind(), is(ErrorKind.MALFORMED_JSON));
    }

    @Test
    public void shouldLocateMockServersOwnWords() {
        assertThat(RequestErrors.described("'host' field is required").getLocation(), is("$.host"));
        assertThat(RequestErrors.described("'host' field is required").getKind(), is(SchemaProblem.Kind.REQUIRED));
        assertThat(RequestErrors.described("query parameter 'name' is required").getLocation(), is("?name"));
        assertThat(RequestErrors.described("cannot specify both 'clear' and 'host'").getLocation(), nullValue());
    }

    @Test
    public void shouldPassOnOnlyMockServersOwnExceptionMessages() {
        SchemaProblem own = RequestErrors.problem(new IllegalArgumentException("unknown mode 'RECORD'"));
        SchemaProblem library = RequestErrors.problem(new IllegalArgumentException("com.example.Thing failed at org.x.Y(Y.java:1)"));

        assertThat(own.getMessage(), is("unknown mode 'RECORD'"));
        assertThat(library.getMessage(), is("it could not be read"));
    }

    @Test
    public void shouldSuggestOnlyANameThatIsClose() {
        assertThat(RequestErrors.closest("pahts", Arrays.asList("path", "method")), is("path"));
        assertThat(RequestErrors.closest("zzzzzz", Arrays.asList("path", "method")), nullValue());
    }

    @Test
    public void shouldSuggestTheOnlyNameAShortenedNameStartsWith() {
        assertThat(RequestErrors.closest("tool", Arrays.asList("provider", "toolName", "atLeast")), is("toolName"));
        assertThat(RequestErrors.closest("TOOL", Arrays.asList("provider", "toolName", "atLeast")), is("toolName"));
        assertThat(RequestErrors.closest("tool", Arrays.asList("toolName", "toolArguments")), nullValue());
        assertThat(RequestErrors.closest("at", Arrays.asList("provider", "atLeast")), nullValue());
    }

    @Test
    public void shouldNameTheSettingThatTurnsAFeatureOn() {
        MockServerError error = RequestErrors.featureDisabled("WASM support is disabled", "wasmEnabled", "false");

        assertThat(error.getStatus(), is(403));
        assertThat(error.text(), containsString("-Dmockserver.wasmEnabled=true"));
        assertThat(error.text(), containsString("MOCKSERVER_WASM_ENABLED"));
    }

    @Test
    public void shouldAnswerAnUnknownExpectationIdWith404() {
        MockServerErrorException notFound = RequestErrors.noExpectationWithId("nope");

        assertThat(notFound, instanceOf(IllegalArgumentException.class));
        assertThat(notFound.getError().getStatus(), is(404));
        assertThat(notFound.getError().getProblems().get(0).getFound(), is("nope"));
    }

    @Test
    public void shouldAnswerAnUnknownControlPlanePathWith404AndAClosePath() {
        HttpResponse response = ControlPlaneEndpoints.unknownEndpointResponse(request("/mockserver/expectatoin").withMethod("PUT"));

        assertThat(response.getStatusCode(), is(404));
        assertThat(response.getBodyAsString(), containsString("did you mean /mockserver/expectation?"));
        assertThat(response.getBodyAsString(), containsString("kind: UNKNOWN_ENDPOINT"));
    }

    @Test
    public void shouldAnswerAWrongMethodWith405AndTheMethodsAllowed() {
        HttpResponse response = ControlPlaneEndpoints.unknownEndpointResponse(request("/mockserver/audit").withMethod("DELETE"));

        assertThat(response.getStatusCode(), is(405));
        assertThat(response.getFirstHeader("allow"), is("GET"));
    }

    @Test
    public void shouldMatchATemplatedPath() {
        HttpRequest get = request("/mockserver/scenario/checkout").withMethod("GET");
        HttpRequest delete = request("/mockserver/scenario/checkout").withMethod("DELETE");

        assertThat(ControlPlaneEndpoints.unknownEndpointResponse(get), nullValue());
        assertThat(ControlPlaneEndpoints.unknownEndpointResponse(delete).getStatusCode(), is(405));
    }

    @Test
    public void shouldLeaveOtherPathsAndKnownOperationsAlone() {
        assertThat(ControlPlaneEndpoints.unknownEndpointResponse(request("/orders").withMethod("GET")), nullValue());
        assertThat(ControlPlaneEndpoints.unknownEndpointResponse(request("/mockserver/expectation").withMethod("PUT")), nullValue());
        assertThat(ControlPlaneEndpoints.unknownEndpointResponse(request("/mockserver/ready").withMethod("HEAD")), nullValue());
        assertThat(ControlPlaneEndpoints.unknownEndpointResponse(request("/mockserver/nope").withMethod("OPTIONS")), nullValue());
    }
}
