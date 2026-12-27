package org.mockserver.load;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.logging.MockServerLogger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.openapi.examples.ExampleBuilder.SAMPLE_EMAIL_PROPERTY_VALUE;

/**
 * Proves {@code generateRealisticExampleValues} set on the {@link org.mockserver.configuration.Configuration}
 * instance (as {@code PUT /mockserver/configuration} does) reaches the request bodies of a load scenario
 * generated from OpenAPI. The static store is left at its default {@code false}, so reading it instead
 * yields the fixed sample.
 */
public class LoadScenarioFromOpenAPIRealisticValuesTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(LoadScenarioFromOpenAPIRealisticValuesTest.class);

    private static final String SPEC = "{"
        + "\"openapi\": \"3.0.0\","
        + "\"info\": { \"title\": \"Contacts\", \"version\": \"1.0.0\" },"
        + "\"paths\": { \"/contacts\": { \"post\": {"
        + "  \"operationId\": \"createContact\","
        + "  \"requestBody\": { \"required\": true, \"content\": { \"application/json\": { \"schema\": {"
        + "    \"type\": \"object\", \"required\": [\"email\"], \"properties\": { \"email\": { \"type\": \"string\", \"format\": \"email\" } } } } } },"
        + "  \"responses\": { \"201\": { \"description\": \"created\" } }"
        + "} } } }";

    @Test
    public void shouldUseRealisticValuesSetOnConfigurationInstanceForRequestBodies() throws Exception {
        assertThat("static store must keep its default for this test to discriminate", ConfigurationProperties.generateRealisticExampleValues(), is(false));

        LoadScenario scenario = LoadScenarioFromOpenAPI.generate("contacts", SPEC, null, null, LOGGER, configuration().generateRealisticExampleValues(true));

        assertThat(email(scenario), is(not(SAMPLE_EMAIL_PROPERTY_VALUE)));
    }

    @Test
    public void shouldUseFixedSampleWhenConfigurationInstanceDisablesRealisticValues() throws Exception {
        LoadScenario scenario = LoadScenarioFromOpenAPI.generate("contacts", SPEC, null, null, LOGGER, configuration().generateRealisticExampleValues(false));

        assertThat(email(scenario), is(SAMPLE_EMAIL_PROPERTY_VALUE));
    }

    private static String email(LoadScenario scenario) throws Exception {
        assertThat(scenario.getSteps(), hasSize(1));
        return new ObjectMapper().readTree(scenario.getSteps().get(0).getRequest().getBodyAsString()).get("email").asText();
    }
}
