package org.mockserver.authentication.authorization;

import org.junit.Test;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.authentication.basic.BasicAuthenticationHandler;
import org.mockserver.authentication.jwt.JWTAuthenticationHandler;
import org.mockserver.authentication.mtls.MTLSAuthenticationHandler;
import org.mockserver.authentication.oidc.OidcAuthenticationHandler;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;

public class ControlPlaneNamespaceBindingTest {

    private static Map<String, Set<String>> mapping() {
        Map<String, Set<String>> mapping = new LinkedHashMap<>();
        mapping.put("scope:team-a", Set.of("payments"));
        mapping.put("sub:team-b", Set.of("search"));
        mapping.put("dn:CN=ci-bot,O=Acme", Set.of("ci"));
        mapping.put("user:alice", Set.of("orders"));
        mapping.put("scope:platform-admins", Set.of("*"));
        return mapping;
    }

    private static AuthenticationResult caller(String principal, Map<String, Object> claims, Set<String> scopes) {
        return AuthenticationResult.authenticated(principal, "verified-test", claims, scopes);
    }

    private static AuthenticationResult from(String source, String principal) {
        return AuthenticationResult.authenticated(principal, source, Map.of(), Set.of());
    }

    @Test
    public void noMappingLeavesEveryCallerUnbound() {
        assertThat(ControlPlaneNamespaceBinding.bind(Map.of(), caller("anyone", Map.of(), Set.of("team-a"))), sameInstance(ControlPlaneNamespaceBinding.UNRESTRICTED));
        Map<String, Set<String>> noMapping = null;
        assertThat(ControlPlaneNamespaceBinding.bind(noMapping, null), sameInstance(ControlPlaneNamespaceBinding.UNRESTRICTED));
        assertThat(ControlPlaneNamespaceBinding.UNRESTRICTED.allows(null), is(true));
        assertThat(ControlPlaneNamespaceBinding.UNRESTRICTED.allows("anything"), is(true));
    }

    @Test
    public void bindsByVerifiedScope() {
        ControlPlaneNamespaceBinding binding = ControlPlaneNamespaceBinding.bind(mapping(), caller(null, Map.of(), Set.of("team-a")));

        assertThat(binding.isRestricted(), is(true));
        assertThat(binding.namespaces(), contains("payments"));
        assertThat(binding.soleNamespace(), is("payments"));
        assertThat(binding.allows("payments"), is(true));
        assertThat(binding.allows("search"), is(false));
    }

    @Test
    public void neverAllowsARestrictedCallerTheGlobalNamespace() {
        ControlPlaneNamespaceBinding binding = ControlPlaneNamespaceBinding.bind(mapping(), caller(null, Map.of(), Set.of("team-a")));

        assertThat(binding.allows(null), is(false));
    }

    @Test
    public void bindsEachIdentityOnlyByTheKeyTypeOfTheMechanismThatVerifiedIt() {
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), from(MTLSAuthenticationHandler.PRINCIPAL_SOURCE, "CN=ci-bot,O=Acme")).namespaces(), contains("ci"));
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), from(BasicAuthenticationHandler.PRINCIPAL_SOURCE, "alice")).namespaces(), contains("orders"));
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), from(OidcAuthenticationHandler.PRINCIPAL_SOURCE, "team-b")).namespaces(), contains("search"));
        // a Basic user named like a subject, or an OIDC subject named like a user, matches nothing
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), from(BasicAuthenticationHandler.PRINCIPAL_SOURCE, "team-b")).namespaces(), is(empty()));
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), from(OidcAuthenticationHandler.PRINCIPAL_SOURCE, "alice")).namespaces(), is(empty()));
    }

    @Test
    public void aScopeIsNeverReadAsAnIdentityNorAnIdentityAsAScope() {
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), from(BasicAuthenticationHandler.PRINCIPAL_SOURCE, "team-a")).namespaces(), is(empty()));
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), caller(null, Map.of(), Set.of("alice", "team-b"))).namespaces(), is(empty()));
    }

    @Test
    public void aPrincipalFromAnUnknownMechanismMatchesNoIdentityKey() {
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), caller("alice", Map.of(), Set.of())).namespaces(), is(empty()));
    }

    @Test
    public void bindsByTheSubjectOfAJwtTheJwtHandlerVerified() {
        ControlPlaneNamespaceBinding binding = ControlPlaneNamespaceBinding.bind(mapping(), AuthenticationResult.authenticated(null, JWTAuthenticationHandler.PRINCIPAL_SOURCE,
            Map.of(JWTAuthenticationHandler.VERIFIED_SUBJECT_CLAIM, "team-b"), Set.of()));

        assertThat(binding.namespaces(), contains("search"));
    }

    @Test
    public void readsTheJwtSubjectClaimOnlyFromAJwtSourcedResult() {
        // another mechanism's claims, such as a chain that kept the mTLS result, cannot name a JWT subject
        ControlPlaneNamespaceBinding binding = ControlPlaneNamespaceBinding.bind(mapping(), AuthenticationResult.authenticated("CN=other", MTLSAuthenticationHandler.PRINCIPAL_SOURCE,
            Map.of(JWTAuthenticationHandler.VERIFIED_SUBJECT_CLAIM, "team-b"), Set.of()));

        assertThat(binding.namespaces(), is(empty()));
    }

    @Test
    public void unionsTheNamespacesOfEveryMatchAndHasNoSoleNamespaceThen() {
        ControlPlaneNamespaceBinding binding = ControlPlaneNamespaceBinding.bind(mapping(), AuthenticationResult.authenticated("CN=ci-bot,O=Acme",
            MTLSAuthenticationHandler.PRINCIPAL_SOURCE, Map.of(), Set.of("team-a")));

        assertThat(binding.namespaces(), contains("ci", "payments"));
        assertThat(binding.soleNamespace(), nullValue());
    }

    @Test
    public void theWildcardLeavesTheCallerUnbound() {
        assertThat(ControlPlaneNamespaceBinding.bind(mapping(), caller(null, Map.of(), Set.of("team-a", "platform-admins"))), sameInstance(ControlPlaneNamespaceBinding.UNRESTRICTED));
    }

    @Test
    public void aCallerNoEntryMatchesIsBoundToNoNamespaceFailClosed() {
        ControlPlaneNamespaceBinding unmatched = ControlPlaneNamespaceBinding.bind(mapping(), caller("someone-else", Map.of(), Set.of("viewers")));
        ControlPlaneNamespaceBinding anonymous = ControlPlaneNamespaceBinding.bind(mapping(), null);

        for (ControlPlaneNamespaceBinding binding : new ControlPlaneNamespaceBinding[]{unmatched, anonymous}) {
            assertThat(binding.isRestricted(), is(true));
            assertThat(binding.namespaces(), is(empty()));
            assertThat(binding.allows("payments"), is(false));
            assertThat(binding.soleNamespace(), nullValue());
        }
    }
}
