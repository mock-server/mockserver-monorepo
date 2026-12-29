package org.mockserver.configuration;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;

/**
 * Parsing the {@code controlPlaneNamespaceMapping} property into a match-to-namespaces map, and the snapshot failing
 * closed on a malformed one. Pure parsing and package-private construction, so it runs in the parallel phase.
 */
// @ParallelStateGuardSuppress: parseNamespaceMapping and readJsonProperties are pure static functions that return a
// new value, and the static setter is only called with mappings it refuses before writing; no global state is written.
public class ControlPlaneNamespaceMappingParsingTest {

    @Test
    public void parsesEntriesSeparatedBySemicolonsOrNewLines() {
        Map<String, Set<String>> mapping = ConfigurationProperties.parseNamespaceMapping(" scope:team-a = payments ; user:team-b=search, search-ci\nscope:platform-admins=*");

        assertThat(mapping.keySet(), contains("scope:team-a", "user:team-b", "scope:platform-admins"));
        assertThat(mapping.get("scope:team-a"), contains("payments"));
        assertThat(mapping.get("user:team-b"), contains("search", "search-ci"));
        assertThat(mapping.get("scope:platform-admins"), contains("*"));
    }

    @Test
    public void splitsAtTheLastEqualsSoACertificateSubjectCanBeTheMatch() {
        Map<String, Set<String>> mapping = ConfigurationProperties.parseNamespaceMapping("dn:CN=ci-bot,OU=QA,O=Acme=payments,payments-ci");

        assertThat(mapping.get("dn:CN=ci-bot,OU=QA,O=Acme"), contains("payments", "payments-ci"));
    }

    @Test
    public void mergesTheNamespacesOfARepeatedMatch() {
        Map<String, Set<String>> mapping = ConfigurationProperties.parseNamespaceMapping("scope:team-a=payments;scope:team-a=refunds");

        assertThat(mapping.get("scope:team-a"), contains("payments", "refunds"));
    }

    @Test
    public void parsesAJsonObjectOfNamespacesOrNamespaceArrays() {
        Map<String, Set<String>> mapping = ConfigurationProperties.parseNamespaceMapping("{\"scope:team-a\": \"payments\", \"dn:CN=ci,O=Acme\": [\"search\", \"search-ci\"]}");

        assertThat(mapping.get("scope:team-a"), contains("payments"));
        assertThat(mapping.get("dn:CN=ci,O=Acme"), contains("search", "search-ci"));
    }

    @Test
    public void aJsonPropertyFileKeepsTheObjectAsJsonForTheParser() throws Exception {
        Properties properties = ConfigurationProperties.readJsonProperties(new ByteArrayInputStream(
            "{ \"controlPlaneNamespaceMapping\": { \"scope:team-a\": [\"payments\", \"refunds\"], \"sub:team-b\": \"search\" } }".getBytes(StandardCharsets.UTF_8)));

        Map<String, Set<String>> mapping = ConfigurationProperties.parseNamespaceMapping(properties.getProperty("mockserver.controlPlaneNamespaceMapping"));

        assertThat(mapping.get("scope:team-a"), contains("payments", "refunds"));
        assertThat(mapping.get("sub:team-b"), contains("search"));
    }

    @Test
    public void blankIsNoMapping() {
        assertThat(ConfigurationProperties.parseNamespaceMapping(""), is(anEmptyMap()));
        assertThat(ConfigurationProperties.parseNamespaceMapping(null), is(anEmptyMap()));
        assertThat(ConfigurationProperties.parseNamespaceMapping(" ;\n "), is(anEmptyMap()));
    }

    @Test
    public void refusesAnEntryWithoutAMatchOrANamespaceRatherThanBindingNobody() {
        for (String malformed : new String[]{"scope:team-a", "=payments", "scope:team-a=", "scope:team-a= , ", "{\"scope:team-a\": 3}", "{\"scope:team-a\": [\"\"]}", "{not json"}) {
            IllegalArgumentException refused = assertThrows(malformed, IllegalArgumentException.class, () -> ConfigurationProperties.parseNamespaceMapping(malformed));
            assertThat(refused.getMessage(), containsString("controlPlaneNamespaceMapping"));
        }
    }

    @Test
    public void refusesAnUntypedMatchSoAScopeIsNeverReadAsAUserName() {
        for (String untyped : new String[]{"team-a=payments", "CN=ci,O=Acme=ci", "scope:=payments", "group:team-a=payments", "{\"team-a\": \"payments\"}"}) {
            IllegalArgumentException refused = assertThrows(untyped, IllegalArgumentException.class, () -> ConfigurationProperties.parseNamespaceMapping(untyped));
            assertThat(refused.getMessage(), containsString("scope:, sub:, dn:, user:"));
        }
    }

    @Test
    public void theMapSetterChecksEveryEntryToo() {
        assertThrows(IllegalArgumentException.class, () -> new Configuration().controlPlaneNamespaceMapping(Collections.singletonMap("team-a", Collections.singleton("payments"))));
        assertThrows(IllegalArgumentException.class, () -> new Configuration().controlPlaneNamespaceMapping(Collections.singletonMap("scope:team-a", Collections.emptySet())));
    }

    @Test
    public void theStaticMapSetterRefusesAnEntryWithNoNamespaceBeforeWritingAnything() {
        // it checks every entry before it writes the property, so a refused call leaves no global state behind
        assertThrows(IllegalArgumentException.class, () -> ConfigurationProperties.controlPlaneNamespaceMapping(Collections.singletonMap("scope:team-a", Collections.emptySet())));
        assertThrows(IllegalArgumentException.class, () -> ConfigurationProperties.controlPlaneNamespaceMapping(Collections.singletonMap("team-a", Collections.singleton("payments"))));
    }

    @Test
    public void theFluentStringSetterRefusesAMalformedMapping() {
        assertThrows(IllegalArgumentException.class, () -> new Configuration().controlPlaneNamespaceMapping("scope:team-a"));
    }

    @Test
    public void theSnapshotRethrowsAMalformedMappingWhereverItIsRead() {
        IllegalArgumentException malformed = new IllegalArgumentException("controlPlaneNamespaceMapping entry \"x\" has no \"=\"");
        ControlPlaneAuthenticationSettings settings = new ControlPlaneAuthenticationSettings(
            ControlPlaneAuthenticationSettings.Values.UNSET, ControlPlaneAuthenticationSettings.Values.UNSET, null, malformed, 0L);

        assertThat(assertThrows(IllegalArgumentException.class, settings::controlPlaneNamespaceMapping), is(malformed));
    }

    @Test
    public void theInstanceValueIsCarriedByTheSnapshot() {
        Configuration configuration = new Configuration().controlPlaneNamespaceMapping(Collections.singletonMap("scope:team-a", Collections.singleton("payments")));

        assertThat(ControlPlaneAuthenticationSettings.of(configuration).controlPlaneNamespaceMapping().get("scope:team-a"), contains("payments"));
    }
}
