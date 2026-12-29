package org.mockserver.configuration;

/**
 * A control-plane settings snapshot whose {@code controlPlaneNamespaceMapping} is malformed, for tests outside this
 * package. Only a system property can be malformed, as the instance setters check their value, and a test that set one
 * would change process-wide state.
 */
public final class MalformedNamespaceMappingSettings {

    private MalformedNamespaceMappingSettings() {
    }

    public static ControlPlaneAuthenticationSettings create() {
        return new ControlPlaneAuthenticationSettings(ControlPlaneAuthenticationSettings.Values.UNSET, ControlPlaneAuthenticationSettings.Values.UNSET, null,
            new IllegalArgumentException("controlPlaneNamespaceMapping entry \"x\" has no \"=\""), 0L);
    }
}
