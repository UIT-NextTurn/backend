package com.nextturn.infrastructure.security.keycloak;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Configuration properties binding Keycloak server and OAuth2 resource server settings.
 *
 * @param clientId      Keycloak client identifier (default: nextturn-backend)
 * @param clientSecret  Keycloak client secret for confidential clients
 * @param realm         Keycloak realm name (default: nextturn)
 * @param authServerUrl Base Keycloak server URL
 * @param issuerUri     OIDC issuer URI
 * @param jwkSetUri     JWK Set URI for token verification
 */
@ConfigurationProperties(prefix = "keycloak")
public record KeycloakProperties(
        @DefaultValue("nextturn-backend") String clientId,
        String clientSecret,
        @DefaultValue("nextturn") String realm,
        @DefaultValue("http://localhost:8180") String authServerUrl,
        @DefaultValue("http://localhost:8180/realms/nextturn") String issuerUri,
        @DefaultValue("http://localhost:8180/realms/nextturn/protocol/openid-connect/certs") String jwkSetUri
) {
    public KeycloakProperties {
        if (clientId == null || clientId.isBlank()) {
            clientId = "nextturn-backend";
        }
        if (clientSecret != null) {
            String trimmedSecret = clientSecret.trim();
            if (trimmedSecret.startsWith("${") && trimmedSecret.endsWith("}")) {
                clientSecret = null;
            }
        }
        if (realm == null || realm.isBlank()) {
            realm = "nextturn";
        }
        if (authServerUrl == null || authServerUrl.isBlank() || authServerUrl.equals("http://localhost:8180")) {
            if (issuerUri != null && !issuerUri.isBlank() && !issuerUri.startsWith("http://localhost:8180")) {
                int realmsIdx = issuerUri.indexOf("/realms/");
                authServerUrl = (realmsIdx > 0) ? issuerUri.substring(0, realmsIdx) : issuerUri;
            } else if (authServerUrl == null || authServerUrl.isBlank()) {
                authServerUrl = "http://localhost:8180";
            }
        }
    }

    /**
     * Validates that a non-blank Keycloak client secret is configured at startup
     * unless an explicit test profile ({@code test} or {@code integration}) is active.
     *
     * @param environment active Spring environment
     * @throws IllegalStateException if {@code keycloak.client-secret} is null or blank outside test profiles
     */
    public void validateClientSecret(Environment environment) {
        if (environment != null && environment.acceptsProfiles(Profiles.of("test", "integration"))) {
            return;
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            throw new IllegalStateException(
                    "Missing required configuration property 'keycloak.client-secret' "
                            + "(environment variable KEYCLOAK_CLIENT_SECRET). "
                            + "Refusing to start with a blank Keycloak client secret outside test profiles."
            );
        }
    }

    /**
     * Resolves absolute OAuth2 token endpoint URL (e.g. {@code http://ryan-a1:8180/realms/nextturn/protocol/openid-connect/token}).
     */
    public String tokenEndpoint() {
        if (issuerUri != null && !issuerUri.isBlank()) {
            return issuerUri.replaceAll("/+$", "") + "/protocol/openid-connect/token";
        }
        return String.format("%s/realms/%s/protocol/openid-connect/token",
                authServerUrl.replaceAll("/+$", ""),
                realm);
    }

    /**
     * Resolves absolute OAuth2 authorization endpoint URL (e.g. {@code http://ryan-a1:8180/realms/nextturn/protocol/openid-connect/auth}).
     */
    public String authEndpoint() {
        if (issuerUri != null && !issuerUri.isBlank()) {
            return issuerUri.replaceAll("/+$", "") + "/protocol/openid-connect/auth";
        }
        return String.format("%s/realms/%s/protocol/openid-connect/auth",
                authServerUrl.replaceAll("/+$", ""),
                realm);
    }

    /**
     * Resolves absolute Keycloak Admin Users REST API endpoint (e.g. {@code http://localhost:8180/admin/realms/nextturn/users}).
     */
    public String adminUsersEndpoint() {
        return String.format("%s/admin/realms/%s/users",
                authServerUrl.replaceAll("/+$", ""),
                realm);
    }

    /**
     * Resolves absolute Keycloak Admin Organizations REST API endpoint (e.g. {@code http://localhost:8180/admin/realms/nextturn/organizations}).
     */
    public String adminOrganizationsEndpoint() {
        return String.format("%s/admin/realms/%s/organizations",
                authServerUrl.replaceAll("/+$", ""),
                realm);
    }

    /**
     * Resolves absolute Keycloak Admin Clients REST API endpoint (e.g. {@code http://localhost:8180/admin/realms/nextturn/clients}).
     */
    public String adminClientsEndpoint() {
        return String.format("%s/admin/realms/%s/clients",
                authServerUrl.replaceAll("/+$", ""),
                realm);
    }

    /**
     * Resolves absolute Keycloak Admin Identity Providers REST API endpoint (e.g. {@code http://localhost:8180/admin/realms/nextturn/identity-provider/instances}).
     */
    public String adminIdentityProvidersEndpoint() {
        return String.format("%s/admin/realms/%s/identity-provider/instances",
                authServerUrl.replaceAll("/+$", ""),
                realm);
    }

    /**
     * Resolves absolute OAuth2 logout endpoint URL (e.g. {@code http://ryan-a1:8180/realms/nextturn/protocol/openid-connect/logout}).
     */
    public String logoutEndpoint() {
        if (issuerUri != null && !issuerUri.isBlank()) {
            return issuerUri.replaceAll("/+$", "") + "/protocol/openid-connect/logout";
        }
        return String.format("%s/realms/%s/protocol/openid-connect/logout",
                authServerUrl.replaceAll("/+$", ""),
                realm);
    }
}
