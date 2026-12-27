package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.openapi.OpenAPIParser.buildOpenAPI;
import static org.mockserver.openapi.examples.ExampleBuilder.SAMPLE_EMAIL_PROPERTY_VALUE;
import static org.mockserver.openapi.examples.ExampleBuilder.SAMPLE_UUID_PROPERTY_VALUE;

/**
 * Proves {@code generateRealisticExampleValues} set on the {@link Configuration} instance (as
 * {@code PUT /mockserver/configuration} does) reaches the path, query and body examples a contract test
 * sends. The static store is left at its default {@code false}, so reading it instead yields the fixed samples.
 */
public class OpenApiContractTestRealisticValuesTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(OpenApiContractTestRealisticValuesTest.class);

    private static final String SPEC = "{"
        + "\"openapi\": \"3.0.0\","
        + "\"info\": { \"title\": \"Contacts\", \"version\": \"1.0.0\" },"
        + "\"paths\": { \"/contacts/{contactId}\": { \"put\": {"
        + "  \"operationId\": \"updateContact\","
        + "  \"parameters\": ["
        + "    { \"name\": \"contactId\", \"in\": \"path\", \"required\": true, \"schema\": { \"type\": \"string\", \"format\": \"uuid\" } },"
        + "    { \"name\": \"requestId\", \"in\": \"query\", \"required\": true, \"schema\": { \"type\": \"string\", \"format\": \"uuid\" } }"
        + "  ],"
        + "  \"requestBody\": { \"required\": true, \"content\": { \"application/json\": { \"schema\": {"
        + "    \"type\": \"object\", \"required\": [\"email\"], \"properties\": { \"email\": { \"type\": \"string\", \"format\": \"email\" } } } } } },"
        + "  \"responses\": { \"204\": { \"description\": \"updated\" } }"
        + "} } } }";

    @Test
    public void shouldUseRealisticValuesSetOnConfigurationInstanceForContractTestRequests() throws Exception {
        assertThat("static store must keep its default for this test to discriminate", ConfigurationProperties.generateRealisticExampleValues(), is(false));
        List<HttpRequest> sent = new ArrayList<>();

        new OpenApiContractTest(LOGGER, configuration().generateRealisticExampleValues(true))
            .runContractTests(SPEC, "http://localhost", null, request -> {
                sent.add(request);
                return response().withStatusCode(204);
            });

        assertThat(sent, hasSize(1));
        assertRealistic(sent.get(0));
    }

    @Test
    public void shouldUseFixedSamplesWhenConfigurationInstanceDisablesRealisticValues() throws Exception {
        List<HttpRequest> sent = new ArrayList<>();

        new OpenApiContractTest(LOGGER, configuration().generateRealisticExampleValues(false))
            .runContractTests(SPEC, "http://localhost", null, request -> {
                sent.add(request);
                return response().withStatusCode(204);
            });

        assertThat(sent, hasSize(1));
        HttpRequest request = sent.get(0);
        assertThat(request.getPath().getValue(), is("/contacts/" + SAMPLE_UUID_PROPERTY_VALUE));
        assertThat(request.getFirstQueryStringParameter("requestId"), is(SAMPLE_UUID_PROPERTY_VALUE));
        assertThat(email(request), is(SAMPLE_EMAIL_PROPERTY_VALUE));
    }

    @Test
    public void shouldUseRealisticValuesSetOnConfigurationInstanceForResiliencyBaseRequest() throws Exception {
        // OpenApiResiliencyTest mutates the request this overload builds
        Configuration configuration = configuration().generateRealisticExampleValues(true);
        OpenAPI openAPI = buildOpenAPI(SPEC, LOGGER, configuration);
        Operation operation = openAPI.getPaths().get("/contacts/{contactId}").getPut();

        HttpRequest request = new OpenApiContractTest(LOGGER, configuration).buildExampleRequest(openAPI, "PUT", "/contacts/{contactId}", operation);

        assertRealistic(request);
    }

    private static void assertRealistic(HttpRequest request) throws Exception {
        assertThat(request.getPath().getValue(), is(not("/contacts/" + SAMPLE_UUID_PROPERTY_VALUE)));
        assertThat(request.getFirstQueryStringParameter("requestId"), is(not(SAMPLE_UUID_PROPERTY_VALUE)));
        assertThat(email(request), is(not(SAMPLE_EMAIL_PROPERTY_VALUE)));
    }

    private static String email(HttpRequest request) throws Exception {
        return new ObjectMapper().readTree(request.getBodyAsString()).get("email").asText();
    }
}
