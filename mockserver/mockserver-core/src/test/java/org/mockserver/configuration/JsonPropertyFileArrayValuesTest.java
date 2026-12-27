package org.mockserver.configuration;

import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.Test;
import org.mockserver.authentication.basic.BasicAuthenticationCredentials;
import org.mockserver.model.Header;
import org.mockserver.model.ProxyPassMapping;
import org.mockserver.proxyconfiguration.ForwardTargetHostPolicy;
import org.mockserver.responseheaders.DefaultResponseHeaders;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertThrows;

/**
 * A JSON property file may give a list property as a JSON array. The shared ObjectMapper reads JSON
 * arrays as {@code Object[]}, not as a {@code Collection}, so an array used to be stored as
 * {@code [Ljava.lang.Object;@...} rather than the comma-separated list a properties file holds.
 *
 * <p>Uses the package-private {@link ConfigurationProperties#readJsonProperties(InputStream)} so no
 * system property or shared configuration is touched, keeping this safe under parallel execution.
 */
// @ParallelStateGuardSuppress: readJsonProperties(...) and parseScopeMapping(...) are pure static
// functions that build and return a local Properties or map; no global state is read or written.
public class JsonPropertyFileArrayValuesTest {

    private static final String BCRYPT_HASH = "$2y$05$eN7U8toPb2xRBGaKbeSTyeAYbJVd5cnr2kz627EiE.fvEYWn1FBPa";

    // The example JSON configuration file from configuration_properties.html.
    private static final String DOCUMENTED_EXAMPLE = "{\n" +
        "  \"logLevel\": \"INFO\",\n" +
        "  \"maxSocketTimeout\": 120000,\n" +
        "  \"dynamicallyCreateCertificateAuthorityCertificate\": true,\n" +
        "  \"directoryToSaveDynamicSSLCertificate\": \".\",\n" +
        "  \"sslCertificateDomainName\": \"localhost\",\n" +
        "  \"sslSubjectAlternativeNameDomains\": [\"www.example.com\", \"www.another.com\"],\n" +
        "  \"sslSubjectAlternativeNameIps\": [\"127.0.0.1\"],\n" +
        "  \"maxSubjectAlternativeNames\": 100,\n" +
        "  \"sslCertificateLeafValidityInDays\": 397,\n" +
        "  \"enableCORSForAPI\": true,\n" +
        "  \"enableCORSForAllResponses\": true\n" +
        "}";

    @Test
    public void shouldReadSubjectAlternativeNameDomainsFromDocumentedJsonPropertyFile() throws IOException {
        Path propertyFile = Files.createTempFile("mockserver-json-property-file", ".json");
        try {
            Files.write(propertyFile, DOCUMENTED_EXAMPLE.getBytes(StandardCharsets.UTF_8));

            Properties properties;
            try (InputStream inputStream = Files.newInputStream(propertyFile)) {
                properties = ConfigurationProperties.readJsonProperties(inputStream);
            }

            String domains = properties.getProperty("mockserver.sslSubjectAlternativeNameDomains");
            assertThat(domains, is("www.example.com,www.another.com"));
            // the same split sslSubjectAlternativeNameDomains() applies to the property value
            assertThat(new HashSet<>(Arrays.asList(domains.split(","))),
                is(new HashSet<>(Arrays.asList("www.example.com", "www.another.com"))));
            assertThat(properties.getProperty("mockserver.sslSubjectAlternativeNameIps"), is("127.0.0.1"));
            assertThat(properties.getProperty("mockserver.maxSubjectAlternativeNames"), is("100"));
            assertThat(properties.getProperty("mockserver.enableCORSForAPI"), is("true"));
        } finally {
            Files.deleteIfExists(propertyFile);
        }
    }

    @Test
    public void shouldReadStringArrayAsCommaSeparatedList() throws IOException {
        Properties properties = readJson("{ \"controlPlaneOidcRequiredScopes\": [\"read\", \"write\", \"admin\"] }");

        assertThat(properties.getProperty("mockserver.controlPlaneOidcRequiredScopes"), is("read,write,admin"));
    }

    @Test
    public void shouldReadIntegerArrayAsCommaSeparatedList() throws IOException {
        // serverPort accepts a comma-separated list of ports
        Properties properties = readJson("{ \"serverPort\": [1080, 1081] }");

        assertThat(properties.getProperty("mockserver.serverPort"), is("1080,1081"));
    }

    @Test
    public void shouldReadEmptyArrayAsEmptyValue() throws IOException {
        Properties properties = readJson("{ \"sslSubjectAlternativeNameDomains\": [] }");

        assertThat(properties.getProperty("mockserver.sslSubjectAlternativeNameDomains"), is(""));
    }

    @Test
    public void shouldSkipNullArrayElements() throws IOException {
        // the mapper allows missing values, so ["a",,"b"] reads as ["a", null, "b"]
        Properties properties = readJson("{ \"sslSubjectAlternativeNameDomains\": [\"a.com\", null, \"b.com\"], \"controlPlaneOidcRequiredScopes\": [\"read\",,\"write\"] }");

        assertThat(properties.getProperty("mockserver.sslSubjectAlternativeNameDomains"), is("a.com,b.com"));
        assertThat(properties.getProperty("mockserver.controlPlaneOidcRequiredScopes"), is("read,write"));
    }

    @Test
    public void shouldJoinAnElementContainingACommaAsThePropertiesFormWould() throws IOException {
        Properties properties = readJson("{ \"sslSubjectAlternativeNameDomains\": [\"a.com\", \"b,c.com\"], \"logLevel\": \"INFO\" }");

        assertThat(properties.getProperty("mockserver.sslSubjectAlternativeNameDomains"), is("a.com,b,c.com"));
        assertThat(properties.getProperty("mockserver.logLevel"), is("INFO"));
    }

    @Test
    public void shouldKeepAnAllowListWhoseElementContainsASeparatorSoItFailsClosed() throws IOException {
        // dropping the value would leave no allow-list, so MockServer would forward anywhere
        Properties properties = readJson("{ \"forwardProxyAllowedHosts\": [\"api.internal, other.internal\"], \"forwardProxyDeniedHosts\": [\"a.internal\", \"not a host!\"] }");

        String allowed = properties.getProperty("mockserver.forwardProxyAllowedHosts");
        assertThat(allowed, is("api.internal, other.internal"));
        ForwardTargetHostPolicy.validate("forwardProxyAllowedHosts", allowed);
        // an entry the parser rejects is rejected exactly as in a .properties file, never removed
        assertThat(properties.getProperty("mockserver.forwardProxyDeniedHosts"), is("a.internal,not a host!"));
        assertThrows(IllegalArgumentException.class,
            () -> ForwardTargetHostPolicy.validate("forwardProxyDeniedHosts", properties.getProperty("mockserver.forwardProxyDeniedHosts")));
    }

    @Test
    public void shouldFlattenNestedArraysAndObjectsForAPropertyThatIsNotJson() throws IOException {
        Properties properties = readJson("{ \"sslSubjectAlternativeNameDomains\": [[\"a.com\", null], \"b.com\"], \"controlPlaneJWTAuthenticationRequiredClaims\": [{ \"scope\": \"x\" }, \"sub\"] }");

        assertThat(properties.getProperty("mockserver.sslSubjectAlternativeNameDomains"), is("a.com,b.com"));
        assertThat(properties.getProperty("mockserver.controlPlaneJWTAuthenticationRequiredClaims"), is("scope=x,sub"));
    }

    @Test
    public void shouldJoinDefaultResponseHeadersArrayWithPipe() throws IOException {
        Properties properties = readJson("{ \"defaultResponseHeaders\": [\"Server=MockServer\", \"Cache-Control=no-cache, no-store\"] }");

        String value = properties.getProperty("mockserver.defaultResponseHeaders");
        assertThat(value, is("Server=MockServer|Cache-Control=no-cache, no-store"));
        assertThat(DefaultResponseHeaders.parse(value), is(Arrays.asList(
            new Header("Server", "MockServer"),
            new Header("Cache-Control", "no-cache, no-store")
        )));
    }

    @Test
    public void shouldJoinDefaultResponseHeadersObjectAsPipeSeparatedPairs() throws IOException {
        Properties properties = readJson("{ \"defaultResponseHeaders\": { \"Server\": \"MockServer\", \"X-Trace\": \"abc\" } }");

        assertThat(properties.getProperty("mockserver.defaultResponseHeaders"), is("Server=MockServer|X-Trace=abc"));
    }

    @Test
    public void shouldJoinDefaultResponseHeadersElementContainingAPipeAsThePropertiesFormWould() throws IOException {
        Properties properties = readJson("{ \"defaultResponseHeaders\": [\"Server=MockServer\", \"X-Bad=a|b\"] }");

        assertThat(properties.getProperty("mockserver.defaultResponseHeaders"), is("Server=MockServer|X-Bad=a|b"));
    }

    @Test
    public void shouldJoinBasicAuthenticationCredentialsArrayWithSemicolon() throws IOException {
        Properties properties = readJson("{ \"controlPlaneBasicAuthenticationCredentials\": [\"alice:" + BCRYPT_HASH + ":read\", \"bob:" + BCRYPT_HASH + "\"] }");

        String value = properties.getProperty("mockserver.controlPlaneBasicAuthenticationCredentials");
        assertThat(value, is("alice:" + BCRYPT_HASH + ":read;bob:" + BCRYPT_HASH));
        BasicAuthenticationCredentials credentials = BasicAuthenticationCredentials.parse(value, null);
        assertThat(credentials.user("alice").scopes(), is(new HashSet<>(Collections.singletonList("read"))));
        assertThat(credentials.user("bob").scopes(), is(Collections.emptySet()));
    }

    @Test
    public void shouldJoinBasicAuthenticationCredentialsElementContainingASeparatorAsThePropertiesFormWould() throws IOException {
        String semicolon = readJson("{ \"controlPlaneBasicAuthenticationCredentials\": [\"alice:" + BCRYPT_HASH + ";bob:" + BCRYPT_HASH + "\"] }")
            .getProperty("mockserver.controlPlaneBasicAuthenticationCredentials");
        String newLine = readJson("{ \"controlPlaneBasicAuthenticationCredentials\": [\"alice:" + BCRYPT_HASH + "\\nbob:" + BCRYPT_HASH + "\"] }")
            .getProperty("mockserver.controlPlaneBasicAuthenticationCredentials");

        assertThat(semicolon, is("alice:" + BCRYPT_HASH + ";bob:" + BCRYPT_HASH));
        assertThat(newLine, is("alice:" + BCRYPT_HASH + "\nbob:" + BCRYPT_HASH));
        assertThat(BasicAuthenticationCredentials.parse(semicolon, null).user("bob").scopes(), is(Collections.emptySet()));
        assertThat(BasicAuthenticationCredentials.parse(newLine, null).user("bob").scopes(), is(Collections.emptySet()));
    }

    @Test
    public void shouldRejectBasicAuthenticationCredentialsGivenAsAnObjectAtParseNotDropThem() throws IOException {
        Properties properties = readJson("{ \"controlPlaneBasicAuthenticationCredentials\": { \"alice\": \"" + BCRYPT_HASH + "\" } }");

        String value = properties.getProperty("mockserver.controlPlaneBasicAuthenticationCredentials");
        assertThat(value, is("alice=" + BCRYPT_HASH));
        assertThrows(IllegalArgumentException.class, () -> BasicAuthenticationCredentials.parse(value, null));
    }

    @Test
    public void shouldWriteProxyPassArrayOfObjectsAsJsonText() throws IOException {
        Properties properties = readJson("{ \"proxyPass\": [{\"pathPrefix\": \"/api/\", \"targetUri\": \"https://backend:8443/services/\"}] }");

        String value = properties.getProperty("mockserver.proxyPass");
        List<ProxyPassMapping> mappings = ObjectMapperFactory.createObjectMapper().readValue(value, new TypeReference<List<ProxyPassMapping>>() {
        });
        assertThat(mappings.size(), is(1));
        assertThat(mappings.get(0).getPathPrefix(), is("/api/"));
        assertThat(mappings.get(0).getTargetUri(), is("https://backend:8443/services/"));
    }

    @Test
    public void shouldReadProxyPassMappingsAsTheNameGetConfigurationUses() throws IOException {
        Properties properties = readJson("{ \"proxyPassMappings\": [{\"pathPrefix\": \"/api/\", \"targetUri\": \"https://backend:8443/services/\", \"preserveHost\": true}] }");

        assertThat(properties.getProperty("mockserver.proxyPassMappings"), is((String) null));
        List<ProxyPassMapping> mappings = ObjectMapperFactory.createObjectMapper().readValue(properties.getProperty("mockserver.proxyPass"), new TypeReference<List<ProxyPassMapping>>() {
        });
        assertThat(mappings, is(List.of(ProxyPassMapping.proxyPass("/api/", "https://backend:8443/services/").withPreserveHost(true))));
    }

    @Test
    public void shouldPreferProxyPassOverProxyPassMappingsWhenBothAreGiven() throws IOException {
        for (String json : List.of(
            "{ \"proxyPassMappings\": [{\"pathPrefix\": \"/b/\", \"targetUri\": \"http://b/\"}], \"proxyPass\": [{\"pathPrefix\": \"/a/\", \"targetUri\": \"http://a/\"}] }",
            "{ \"proxyPass\": [{\"pathPrefix\": \"/a/\", \"targetUri\": \"http://a/\"}], \"proxyPassMappings\": [{\"pathPrefix\": \"/b/\", \"targetUri\": \"http://b/\"}] }"
        )) {
            List<ProxyPassMapping> mappings = ObjectMapperFactory.createObjectMapper().readValue(readJson(json).getProperty("mockserver.proxyPass"), new TypeReference<List<ProxyPassMapping>>() {
            });
            assertThat(json, mappings, is(List.of(ProxyPassMapping.proxyPass("/a/", "http://a/"))));
        }
    }

    @Test
    public void shouldWriteLogLevelOverridesObjectAsJsonText() throws IOException {
        Properties properties = readJson("{ \"logLevelOverrides\": { \"org.mockserver.netty\": \"DEBUG\", \"io.netty\": \"WARN\" } }");

        String value = properties.getProperty("mockserver.logLevelOverrides");
        Map<String, String> overrides = ObjectMapperFactory.createObjectMapper().readValue(value, new TypeReference<Map<String, String>>() {
        });
        assertThat(overrides.get("org.mockserver.netty"), is("DEBUG"));
        assertThat(overrides.get("io.netty"), is("WARN"));
    }

    @Test
    public void shouldJoinKeyValueObjectAsCommaSeparatedPairs() throws IOException {
        Properties properties = readJson("{ " +
            "\"controlPlaneJWTAuthenticationMatchingClaims\": { \"iss\": \"issuer\", \"sub\": \"subject\", \"skip\": null }, " +
            "\"controlPlaneScopeMapping\": { \"platform-admins\": \"admin\", \"viewers\": \"read\" } }");

        assertThat(properties.getProperty("mockserver.controlPlaneJWTAuthenticationMatchingClaims"), is("iss=issuer,sub=subject"));
        assertThat(ConfigurationProperties.parseScopeMapping(properties.getProperty("mockserver.controlPlaneScopeMapping")).size(), is(2));
    }

    @Test
    public void shouldJoinKeyValueObjectWhoseValueContainsACommaAsThePropertiesFormWould() throws IOException {
        Properties properties = readJson("{ \"prometheusRemoteWriteHeaders\": { \"X-Scope-OrgID\": \"a,b\" } }");

        assertThat(properties.getProperty("mockserver.prometheusRemoteWriteHeaders"), is("X-Scope-OrgID=a,b"));
    }

    private static Properties readJson(String json) throws IOException {
        return ConfigurationProperties.readJsonProperties(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }
}
