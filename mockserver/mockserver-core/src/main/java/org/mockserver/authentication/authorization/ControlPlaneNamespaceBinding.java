package org.mockserver.authentication.authorization;

import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.authentication.basic.BasicAuthenticationHandler;
import org.mockserver.authentication.jwt.JWTAuthenticationHandler;
import org.mockserver.authentication.mtls.MTLSAuthenticationHandler;
import org.mockserver.authentication.oidc.OidcAuthenticationHandler;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.configuration.ControlPlaneAuthenticationSettings;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The namespaces an authenticated control-plane caller may use, from {@code controlPlaneNamespaceMapping}.
 * <p>
 * Each mapping key is typed, so a scope can never be read as a user name: {@value #SCOPE} matches a verified scope or
 * group, {@value #SUBJECT} an OIDC subject or the subject of a token the JWT handler verified, {@value #CERTIFICATE_SUBJECT}
 * a client certificate subject and {@value #USER} a Basic user name. The caller may use the union of the namespaces
 * its keys map to; a key mapped to {@value ConfigurationProperties#ANY_NAMESPACE} leaves it unbound.
 * Fail-closed: with a mapping configured, a caller none of whose keys match is bound to no namespace at all.
 * <p>
 * Immutable; enforcement (403, defaulting the namespace) is the caller's responsibility.
 */
public final class ControlPlaneNamespaceBinding {

    /**
     * Not bound to namespaces: no mapping is configured, or the caller maps to every namespace.
     */
    public static final ControlPlaneNamespaceBinding UNRESTRICTED = new ControlPlaneNamespaceBinding(null);

    public static final String SCOPE = "scope:";
    public static final String SUBJECT = "sub:";
    public static final String CERTIFICATE_SUBJECT = "dn:";
    public static final String USER = "user:";
    /**
     * Every mapping key starts with one of these.
     */
    public static final List<String> MATCH_TYPES = List.of(SCOPE, SUBJECT, CERTIFICATE_SUBJECT, USER);

    // null when unrestricted
    private final Set<String> namespaces;

    private ControlPlaneNamespaceBinding(Set<String> namespaces) {
        this.namespaces = namespaces;
    }

    /**
     * Whether {@code controlPlaneNamespaceMapping} is set, which turns on the render-time restrictions every template
     * gets. Allocates nothing when it is not set. A mapping that cannot be parsed counts as set, so the restrictions
     * fail closed.
     */
    public static boolean configured(org.mockserver.configuration.Configuration configuration) {
        return configured(ControlPlaneAuthenticationSettings.of(configuration));
    }

    /**
     * As {@link #configured(org.mockserver.configuration.Configuration)}, from a snapshot the caller already holds.
     */
    public static boolean configured(ControlPlaneAuthenticationSettings settings) {
        try {
            Map<String, Set<String>> mapping = settings.controlPlaneNamespaceMapping();
            return mapping != null && !mapping.isEmpty();
        } catch (RuntimeException malformed) {
            return true;
        }
    }

    /**
     * @param mapping the configured mapping, null or empty when namespaces are not bound to callers
     * @param result  the caller's authentication result, null when it has none
     */
    public static ControlPlaneNamespaceBinding bind(Map<String, Set<String>> mapping, AuthenticationResult result) {
        if (mapping == null || mapping.isEmpty()) {
            return UNRESTRICTED;
        }
        Set<String> namespaces = new TreeSet<>();
        if (result != null) {
            if (collect(mapping, identityKey(result), namespaces)) {
                return UNRESTRICTED;
            }
            for (String scope : result.getScopes()) {
                if (collect(mapping, SCOPE + scope, namespaces)) {
                    return UNRESTRICTED;
                }
            }
        }
        return new ControlPlaneNamespaceBinding(Collections.unmodifiableSet(namespaces));
    }

    // the typed key of the identity the mechanism that produced the result verified; a principal whose source is
    // unknown (a custom handler) matches no key, so only its scopes can bind it
    private static String identityKey(AuthenticationResult result) {
        String source = result.getPrincipalSource();
        if (JWTAuthenticationHandler.PRINCIPAL_SOURCE.equals(source)) {
            Object subject = result.getClaims().get(JWTAuthenticationHandler.VERIFIED_SUBJECT_CLAIM);
            return subject instanceof String ? SUBJECT + subject : null;
        }
        String principal = result.getPrincipal();
        if (principal == null) {
            return null;
        }
        if (OidcAuthenticationHandler.PRINCIPAL_SOURCE.equals(source)) {
            return SUBJECT + principal;
        }
        if (MTLSAuthenticationHandler.PRINCIPAL_SOURCE.equals(source)) {
            return CERTIFICATE_SUBJECT + principal;
        }
        if (BasicAuthenticationHandler.PRINCIPAL_SOURCE.equals(source)) {
            return USER + principal;
        }
        return null;
    }

    // true when the key leaves the caller unbound
    private static boolean collect(Map<String, Set<String>> mapping, String key, Set<String> namespaces) {
        if (key == null) {
            return false;
        }
        Set<String> mapped = mapping.get(key);
        if (mapped == null) {
            return false;
        }
        if (mapped.contains(ConfigurationProperties.ANY_NAMESPACE)) {
            return true;
        }
        namespaces.addAll(mapped);
        return false;
    }

    /**
     * @return true when the caller may use only {@link #namespaces()}
     */
    public boolean isRestricted() {
        return namespaces != null;
    }

    /**
     * @return the namespaces a restricted caller may use, possibly none; empty when unrestricted
     */
    public Set<String> namespaces() {
        return namespaces != null ? namespaces : Collections.emptySet();
    }

    /**
     * @return true when the caller may use {@code namespace}; a restricted caller may never use the global (blank) one
     */
    public boolean allows(String namespace) {
        return namespaces == null || (namespace != null && namespaces.contains(namespace));
    }

    /**
     * @return the namespace a request that names none is given: the caller's only namespace, or null
     */
    public String soleNamespace() {
        return namespaces != null && namespaces.size() == 1 ? namespaces.iterator().next() : null;
    }
}
