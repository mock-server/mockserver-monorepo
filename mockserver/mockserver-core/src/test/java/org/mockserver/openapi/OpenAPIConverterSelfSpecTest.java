package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Imports MockServer's own OpenAPI specification as an expectation source, without network access:
 * see {@link MockServerOwnSpec}.
 */
public class OpenAPIConverterSelfSpecTest {

    private final MockServerLogger mockServerLogger = new MockServerLogger(OpenAPIConverterSelfSpecTest.class);

    @Test
    public void shouldBuildAnExpectationForEveryOperationInMockServersOwnSpec() {
        // given
        String spec = MockServerOwnSpec.hermeticSpec();

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null);

        // then
        assertEveryOperationHasAResponse(spec, expectations);
    }

    @Test
    public void shouldGenerateTheFirstEnumValueForATypelessEnumReachedThroughAReference() throws Exception {
        // given
        String spec = MockServerOwnSpec.hermeticSpec();

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null);

        // then
        assertProtocolEnumHasItsFirstValue(expectations);
    }

    @Test
    public void shouldImportMockServersOwnSpecWhenTheRemoteMetaSchemaCannotBeFetched() throws Exception {
        // given - an unresolvable meta-schema leaves component $refs such as Protocol unresolved, so a
        // model with no example used to be recorded in the reference cache, which threw
        String spec = MockServerOwnSpec.specWithUnreachableMetaSchema();

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null);

        // then
        assertEveryOperationHasAResponse(spec, expectations);
        assertProtocolEnumHasItsFirstValue(expectations);
    }

    private static void assertEveryOperationHasAResponse(String spec, List<Expectation> expectations) {
        assertThat(expectations.size(), is(MockServerOwnSpec.operationCount(spec)));
        for (Expectation expectation : expectations) {
            assertThat(expectation.getHttpRequest().toString(), expectation.getHttpResponse(), is(notNullValue()));
            // status-tolerance-ok: each of the spec's operations declares its own status; this asserts only that a real one was built
            assertThat(expectation.getHttpRequest().toString(), expectation.getHttpResponse().getStatusCode(), is(both(greaterThanOrEqualTo(200)).and(lessThan(600))));
        }
    }

    private static void assertProtocolEnumHasItsFirstValue(List<Expectation> expectations) throws Exception {
        // Protocol is declared as an enum with no type and is reached via HttpRequest.protocol
        Optional<Expectation> loadScenario = expectations.stream()
            .filter(expectation -> "GET /mockserver/loadScenario/{name}".equals(((OpenAPIDefinition) expectation.getHttpRequest()).getOperationId()))
            .findFirst();
        assertThat(loadScenario.isPresent(), is(true));
        JsonNode body = ObjectMapperFactory.createObjectMapper().readTree(loadScenario.get().getHttpResponse().getBodyAsString());
        assertThat(body.findValuesAsText("protocol"), hasItem("HTTP_1_1"));
    }
}
