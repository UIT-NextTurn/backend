package com.nextturn.infrastructure.security.keycloak;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nextturn.constant.DashboardRouteConstant;
import com.nextturn.constant.KeycloakClaimConstant;
import com.nextturn.constant.OAuth2Constant;
import com.nextturn.constant.TenantClaimConstant;
import com.nextturn.dto.auth.AuthTokenResponse;
import com.nextturn.dto.auth.ConfigureIdpRequest;
import com.nextturn.dto.auth.TenantIdpResponse;
import com.nextturn.enums.StaffRole;
import com.nextturn.enums.UserRole;
import com.nextturn.exception.BaseException;
import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.exception.admin.AdminException;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.exception.auth.AuthException;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.exception.system.SystemException;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Service orchestrating OAuth2 token lifecycle with Keycloak IAM:
 * - Authorization code token exchange
 * - Direct access grant (username & password) login
 * - Refresh token renewal
 * - Token claim decoding and client role verification
 */
@Service
public class KeycloakTokenService {

    private static final Logger log = LoggerFactory.getLogger(KeycloakTokenService.class);

    /** Keycloak user attribute/claim linking a customer to {@code central__users.id}. */
    private static final String CUSTOMER_CENTRAL_USER_ID_ATTRIBUTE = "central_user_id";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final KeycloakProperties properties;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private DashboardStreamSessionService streamSessionService;

    @Autowired
    public KeycloakTokenService(
            KeycloakProperties properties,
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper
    ) {
        this(properties,
                (restClientBuilder != null ? restClientBuilder : RestClient.builder()).build(),
                objectMapper);
    }

    /**
     * Package-private constructor allowing tests to inject a pre-built {@link RestClient}
     * (e.g. bound to {@code MockRestServiceServer}) so per-user token orchestration can be
     * exercised offline without contacting a live Keycloak instance.
     */
    KeycloakTokenService(KeycloakProperties properties, RestClient restClient, ObjectMapper objectMapper) {
        this.properties = properties;
        this.restClient = restClient != null ? restClient : RestClient.builder().build();
        this.objectMapper = objectMapper;
    }

    public KeycloakTokenService(KeycloakProperties properties, ObjectMapper objectMapper) {
        this(properties, RestClient.builder(), objectMapper);
    }

    /**
     * Optional dashboard stream session registry so user suspension/deletion also evicts browser SSE connections.
     */
    @Autowired(required = false)
    public void setStreamSessionService(DashboardStreamSessionService streamSessionService) {
        this.streamSessionService = streamSessionService;
    }

    /**
     * Tombstones every Dashboard SSE session bound to the given user, tolerating registry failures so the
     * Keycloak SSO logout still proceeds.
     */
    private void revokeDashboardStreamSessions(String userId) {
        if (streamSessionService == null) {
            return;
        }
        try {
            streamSessionService.revokeAllForUser(userId);
        } catch (RuntimeException ex) {
            LogContract.warn(log, LogDomain.SECURITY, "sse_stream_user_revoked_on_logout")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
        }
    }

    /**
     * Exchanges an authorization code for JWT tokens via Keycloak token endpoint.
     */
    public AuthTokenResponse exchangeAuthorizationCode(String code, String redirectUri) {
        MultiValueMap<String, String> formData = new LinkedMultiValueMap<>();
        formData.add(OAuth2Constant.PARAM_GRANT_TYPE, OAuth2Constant.GRANT_TYPE_AUTHORIZATION_CODE);
        formData.add(OAuth2Constant.PARAM_CLIENT_ID, properties.clientId());
        if (properties.clientSecret() != null && !properties.clientSecret().isBlank()) {
            formData.add(OAuth2Constant.PARAM_CLIENT_SECRET, properties.clientSecret());
        }
        formData.add(OAuth2Constant.PARAM_CODE, code);
        formData.add(OAuth2Constant.PARAM_REDIRECT_URI, redirectUri);

        return executeTokenRequest(formData);
    }


    /**
     * Refreshes expired access tokens using an active refresh token.
     */
    public AuthTokenResponse refreshAccessToken(String refreshToken) {
        MultiValueMap<String, String> formData = new LinkedMultiValueMap<>();
        formData.add(OAuth2Constant.PARAM_GRANT_TYPE, OAuth2Constant.GRANT_TYPE_REFRESH_TOKEN);
        formData.add(OAuth2Constant.PARAM_CLIENT_ID, properties.clientId());
        if (properties.clientSecret() != null && !properties.clientSecret().isBlank()) {
            formData.add(OAuth2Constant.PARAM_CLIENT_SECRET, properties.clientSecret());
        }
        formData.add(OAuth2Constant.PARAM_REFRESH_TOKEN, refreshToken);

        return executeTokenRequest(formData);
    }

    /**
     * Posts form data to Keycloak /protocol/openid-connect/token and parses response.
     */
    private AuthTokenResponse executeTokenRequest(MultiValueMap<String, String> formData) {
        String tokenUrl = properties.tokenEndpoint();

        try {
            String responseBody = restClient.post()
                    .uri(tokenUrl)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(formData)
                    .retrieve()
                    .body(String.class);

            if (responseBody == null || responseBody.isBlank()) {
                throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Empty token response received from Keycloak");
            }

            JsonNode tokenJson = objectMapper.readTree(responseBody);
            String accessToken = tokenJson.path(OAuth2Constant.FIELD_ACCESS_TOKEN).asText(null);
            String refreshToken = tokenJson.path(OAuth2Constant.FIELD_REFRESH_TOKEN).asText(null);
            String idToken = tokenJson.path(OAuth2Constant.FIELD_ID_TOKEN).asText(null);
            Long expiresIn = tokenJson.has(OAuth2Constant.FIELD_EXPIRES_IN) ? tokenJson.path(OAuth2Constant.FIELD_EXPIRES_IN).asLong() : null;
            Long refreshExpiresIn = tokenJson.has(OAuth2Constant.FIELD_REFRESH_EXPIRES_IN) ? tokenJson.path(OAuth2Constant.FIELD_REFRESH_EXPIRES_IN).asLong() : null;
            String tokenType = tokenJson.path(OAuth2Constant.FIELD_TOKEN_TYPE).asText(OAuth2Constant.TOKEN_TYPE_BEARER);

            if (accessToken == null || accessToken.isBlank()) {
                throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Access token missing in Keycloak response");
            }

            return parseAndValidateAccessToken(
                    accessToken,
                    refreshToken,
                    idToken,
                    expiresIn,
                    refreshExpiresIn,
                    tokenType
            );
        } catch (RestClientResponseException ex) {
            String errorDetails = extractErrorDescription(ex.getResponseBodyAsString());
            LogContract.warn(log, LogDomain.AUTH, "keycloak_token_request")
                    .outcome(LogOutcome.REJECTED)
                    .field("httpStatus", ex.getStatusCode())
                    .reason(errorDetails != null ? errorDetails : ex.getResponseBodyAsString())
                    .emit();
            if (ex.getStatusCode().value() == 400 || ex.getStatusCode().value() == 401) {
                String message = errorDetails != null && !errorDetails.isBlank()
                        ? errorDetails
                        : "Invalid credentials or authorization code";
                throw new AuthException(AuthErrorCode.INVALID_CREDENTIALS, message);
            }
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE, "Authentication provider service encountered an error");
        } catch (AuthException ex) {
            throw ex;
        } catch (Exception ex) {
            LogContract.error(log, LogDomain.AUTH, "keycloak_token_communication")
                    .outcome(LogOutcome.FAILED)
                    .causeWithStack(ex)
                    .emit();
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE, "Unable to communicate with authentication provider");
        }
    }

    /**
     * Revokes the active refresh token and terminates the user's SSO session in Keycloak.
     *
     * @param refreshToken OAuth2 refresh token to revoke
     */
    public void logout(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return;
        }

        if (refreshToken.startsWith("mock-") || refreshToken.equals("test-refresh-token")) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_mock_logout")
                    .field("tokenPrefix", LogContract.maskSecret(refreshToken))
                    .emit();
            return;
        }

        try {
            MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
            body.add(OAuth2Constant.PARAM_CLIENT_ID, properties.clientId());
            if (properties.clientSecret() != null && !properties.clientSecret().isBlank()) {
                body.add(OAuth2Constant.PARAM_CLIENT_SECRET, properties.clientSecret());
            }
            body.add(OAuth2Constant.PARAM_REFRESH_TOKEN, refreshToken.trim());

            restClient.post()
                    .uri(properties.logoutEndpoint())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();

            LogContract.info(log, LogDomain.AUTH, "keycloak_logout")
                    .outcome(LogOutcome.SUCCESS)
                    .emit();
        } catch (RestClientResponseException ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_logout")
                    .outcome(LogOutcome.DEGRADED)
                    .field("httpStatus", ex.getStatusCode())
                    .reason(ex.getResponseBodyAsString())
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_logout")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
        }
    }

    /**
     * Decodes the access token payload, extracts client roles and tenant context,
     * and strictly rejects END_USER roles.
     */
    public AuthTokenResponse parseAndValidateAccessToken(
            String accessToken,
            String refreshToken,
            String idToken,
            Long expiresIn,
            Long refreshExpiresIn,
            String tokenType
    ) {
        try {
            String[] parts = accessToken.split("\\.");
            if (parts.length < 2) {
                throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Malformed JWT structure");
            }

            byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode payload = objectMapper.readTree(new String(decoded, StandardCharsets.UTF_8));

            String userId = payload.path(OAuth2Constant.FIELD_SUB).asText(null);
            String email = payload.path(OAuth2Constant.FIELD_EMAIL).asText(null);
            String tenantCode = extractTenantCode(payload);

            String fullName = payload.has(OAuth2Constant.FIELD_NAME) ? payload.path(OAuth2Constant.FIELD_NAME).asText(null) : null;
            if (fullName == null && payload.has(OAuth2Constant.FIELD_GIVEN_NAME)) {
                String given = payload.path(OAuth2Constant.FIELD_GIVEN_NAME).asText("");
                String family = payload.path(OAuth2Constant.FIELD_FAMILY_NAME).asText("");
                fullName = (given + " " + family).trim();
            }
            if (fullName == null || fullName.isBlank()) {
                fullName = payload.has(OAuth2Constant.FIELD_PREFERRED_USERNAME) ? payload.path(OAuth2Constant.FIELD_PREFERRED_USERNAME).asText(null) : null;
            }

            List<String> roles = extractRoles(payload);

            // =========================================================================
            // Role Enforcement: Allow SUPERADMIN, TENANT_ADMIN, COUNTER_STAFF
            // Disallow END_USER from logging into staff/management portal
            // =========================================================================
            boolean hasSuperAdmin = roles.contains(UserRole.SUPERADMIN_VALUE);
            boolean hasTenantAdmin = roles.contains(UserRole.TENANT_ADMIN_VALUE);
            boolean hasCounterStaff = roles.contains(UserRole.COUNTER_STAFF_VALUE);

            if (!hasSuperAdmin && !hasTenantAdmin && !hasCounterStaff) {
                LogContract.warn(log, LogDomain.SECURITY, "management_login_rejected")
                        .outcome(LogOutcome.REJECTED)
                        .field("user", email != null ? LogContract.maskEmail(email) : userId)
                        .field("roles", roles)
                        .emit();
                throw new AuthException(
                        AuthErrorCode.ROLE_NOT_PERMITTED,
                        "End users (customers) are not permitted to log in via the management portal"
                );
            }

            String primaryRole;
            String targetDashboardUrl;

            if (hasSuperAdmin) {
                primaryRole = UserRole.SUPERADMIN_VALUE;
                targetDashboardUrl = DashboardRouteConstant.SUPERADMIN_DASHBOARD;
            } else if (hasTenantAdmin) {
                primaryRole = UserRole.TENANT_ADMIN_VALUE;
                targetDashboardUrl = DashboardRouteConstant.TENANT_ADMIN_DASHBOARD;
            } else {
                primaryRole = UserRole.COUNTER_STAFF_VALUE;
                targetDashboardUrl = DashboardRouteConstant.COUNTER_STAFF_DASHBOARD;
            }

            return AuthTokenResponse.builder()
                    .accessToken(accessToken)
                    .refreshToken(refreshToken)
                    .idToken(idToken)
                    .expiresIn(expiresIn)
                    .refreshExpiresIn(refreshExpiresIn)
                    .tokenType(tokenType != null ? tokenType : OAuth2Constant.TOKEN_TYPE_BEARER)
                    .userId(userId)
                    .email(email)
                    .fullName(fullName)
                    .roles(roles)
                    .primaryRole(primaryRole)
                    .tenantCode(tenantCode)
                    .targetDashboardUrl(targetDashboardUrl)
                    .build();
        } catch (AuthException ex) {
            throw ex;
        } catch (Exception ex) {
            LogContract.error(log, LogDomain.SECURITY, "jwt_decode")
                    .outcome(LogOutcome.FAILED)
                    .causeWithStack(ex)
                    .emit();
            throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Failed to decode JWT claims");
        }
    }

    /**
     * Retrieves a service account access token using confidential client credentials
     * to perform Keycloak Admin REST API operations.
     */
    public String getServiceAccountToken() {
        MultiValueMap<String, String> formData = new LinkedMultiValueMap<>();
        formData.add(OAuth2Constant.PARAM_GRANT_TYPE, OAuth2Constant.GRANT_TYPE_CLIENT_CREDENTIALS);
        formData.add(OAuth2Constant.PARAM_CLIENT_ID, properties.clientId());
        if (properties.clientSecret() != null && !properties.clientSecret().isBlank()) {
            formData.add(OAuth2Constant.PARAM_CLIENT_SECRET, properties.clientSecret());
        }

        try {
            String tokenUrl = properties.tokenEndpoint();
            String responseBody = restClient.post()
                    .uri(tokenUrl)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(formData)
                    .retrieve()
                    .body(String.class);

            if (responseBody != null && !responseBody.isBlank()) {
                JsonNode tokenJson = objectMapper.readTree(responseBody);
                return tokenJson.path(OAuth2Constant.FIELD_ACCESS_TOKEN).asText(null);
            }
        } catch (Exception ex) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_service_token_unavailable")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
        }
        return null;
    }

    /**
     * Backwards-compatible overload that synchronizes a customer without a central user link.
     *
     * @param email    customer email address
     * @param fullName customer full name
     * @return Keycloak internal user ID, or null if running in offline/mock environment
     */
    public String syncCustomerIdentity(String email, String fullName) {
        return syncCustomerIdentity(email, fullName, null);
    }

    /**
     * Synchronizes customer identity with Keycloak realm via Admin REST API.
     * Enforces Keycloak account status (rejects disabled/locked users with USER_BLOCKED),
     * keeps {@code central_user_id} aligned with {@code central__users.id}, ensures the account
     * is verified with no pending required actions, and auto-provisions the user when absent.
     *
     * @param email         customer email address
     * @param fullName      customer full name
     * @param centralUserId the user's primary key in {@code central__users}, or null
     * @return Keycloak internal user ID, or null if running in offline/mock environment
     */
    public String syncCustomerIdentity(String email, String fullName, String centralUserId) {
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_admin_token_unavailable")
                    .outcome(LogOutcome.DEGRADED)
                    .email(email)
                    .emit();
            return null;
        }

        if (email == null || email.isBlank()) {
            return null;
        }

        String adminUsersUrl = properties.adminUsersEndpoint();
        String normalizedEmail = email.trim().toLowerCase();
        boolean hasCentralUserId = centralUserId != null && !centralUserId.isBlank();

        try {
            JsonNode existingUser = findKeycloakUser(adminToken, normalizedEmail);

            if (existingUser != null) {
                boolean enabled = existingUser.path(OAuth2Constant.FIELD_ENABLED).asBoolean(true);
                if (!enabled) {
                    LogContract.warn(log, LogDomain.AUTH, "customer_blocked_keycloak")
                            .outcome(LogOutcome.REJECTED)
                            .email(normalizedEmail)
                            .emit();
                    throw new AuthException(AuthErrorCode.USER_BLOCKED, "Customer account is disabled in Keycloak");
                }

                String keycloakId = existingUser.path(OAuth2Constant.FIELD_ID).asText(null);
                if (keycloakId == null || keycloakId.isBlank()) {
                    return null;
                }

                assertNotPrivilegedKeycloakUser(adminToken, keycloakId, normalizedEmail);

                if (needsCustomerUpdate(existingUser, hasCentralUserId, centralUserId)) {
                    JsonNode fullUser = getKeycloakUser(adminToken, keycloakId);
                    JsonNode base = fullUser != null ? fullUser : existingUser;
                    updateCustomerUser(adminToken, keycloakId, base, normalizedEmail, fullName, centralUserId);
                }

                assignClientRoleToUser(adminToken, keycloakId, UserRole.END_USER_VALUE);

                LogContract.info(log, LogDomain.AUTH, "customer_keycloak_recognized")
                        .outcome(LogOutcome.SUCCESS)
                        .entity("user", keycloakId)
                        .email(normalizedEmail)
                        .emit();
                return keycloakId;
            }

            // Auto-provision customer in Keycloak if absent
            var userPayload = objectMapper.createObjectNode();
            userPayload.put(OAuth2Constant.FIELD_USERNAME, normalizedEmail);
            userPayload.put(OAuth2Constant.FIELD_EMAIL, normalizedEmail);
            applyFullName(userPayload, fullName);
            userPayload.put(OAuth2Constant.FIELD_ENABLED, true);
            userPayload.put(OAuth2Constant.FIELD_EMAIL_VERIFIED, true);
            userPayload.set("requiredActions", objectMapper.createArrayNode());
            if (hasCentralUserId) {
                var attributes = objectMapper.createObjectNode();
                var centralIdArray = objectMapper.createArrayNode();
                centralIdArray.add(centralUserId);
                attributes.set(CUSTOMER_CENTRAL_USER_ID_ATTRIBUTE, centralIdArray);
                userPayload.set("attributes", attributes);
            }

            var postResponse = restClient.post()
                    .uri(adminUsersUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(userPayload))
                    .retrieve()
                    .toBodilessEntity();

            LogContract.info(log, LogDomain.AUTH, "customer_keycloak_provisioned")
                    .outcome(LogOutcome.SUCCESS)
                    .email(normalizedEmail)
                    .field("httpStatus", postResponse.getStatusCode())
                    .emit();

            String keycloakId = extractIdFromLocation(postResponse.getHeaders().getLocation());
            if (keycloakId == null) {
                JsonNode createdUser = findKeycloakUser(adminToken, normalizedEmail);
                keycloakId = createdUser != null ? createdUser.path(OAuth2Constant.FIELD_ID).asText(null) : null;
            }

            if (keycloakId != null && !keycloakId.isBlank()) {
                assignClientRoleToUser(adminToken, keycloakId, UserRole.END_USER_VALUE);
                return keycloakId;
            }
        } catch (AuthException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            // Do not mask genuine Keycloak HTTP failures as "user not found".
            LogContract.warn(log, LogDomain.AUTH, "customer_keycloak_sync")
                    .outcome(LogOutcome.FAILED)
                    .field("httpStatus", ex.getStatusCode())
                    .email(normalizedEmail)
                    .emit();
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE,
                    "Authentication provider rejected the customer identity synchronization");
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "customer_keycloak_sync_fallback")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
        }

        return null;
    }

    private JsonNode findKeycloakUser(String adminToken, String normalizedContact) {
        String adminUsersUrl = properties.adminUsersEndpoint();
        JsonNode byEmail = searchKeycloakUsers(adminToken, adminUsersUrl + "?email=" + normalizedContact + "&exact=true&briefRepresentation=false");
        if (byEmail != null) {
            return byEmail;
        }
        return searchKeycloakUsers(adminToken, adminUsersUrl + "?username=" + normalizedContact + "&exact=true&briefRepresentation=false");
    }

    private JsonNode searchKeycloakUsers(String adminToken, String searchUrl) {
        try {
            String response = restClient.get()
                    .uri(searchUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);
            if (response != null && !response.isBlank()) {
                JsonNode usersList = objectMapper.readTree(response);
                if (usersList.isArray() && !usersList.isEmpty()) {
                    return usersList.get(0);
                }
            }
        } catch (RestClientResponseException ex) {
            // Surface real Keycloak HTTP errors; only transport/parse problems degrade quietly.
            throw ex;
        } catch (Exception ex) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_customer_lookup")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
        }
        return null;
    }

    private JsonNode getKeycloakUser(String adminToken, String keycloakUserId) {
        try {
            String response = restClient.get()
                    .uri(properties.adminUsersEndpoint() + "/" + keycloakUserId)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);
            if (response != null && !response.isBlank()) {
                return objectMapper.readTree(response);
            }
        } catch (RestClientResponseException ex) {
            throw ex;
        } catch (Exception ex) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_customer_fetch")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("user", keycloakUserId)
                    .cause(ex)
                    .emit();
        }
        return null;
    }

    private void assertNotPrivilegedKeycloakUser(String adminToken, String keycloakUserId, String normalizedEmail) {
        List<String> existingRoles = fetchKeycloakUserRoles(adminToken, keycloakUserId);
        List<String> privilegedRoles = existingRoles.stream()
                .filter(this::isPrivilegedCustomerRole)
                .toList();
        if (!privilegedRoles.isEmpty()) {
            LogContract.warn(log, LogDomain.SECURITY, "customer_auth_privileged_account_rejected")
                    .outcome(LogOutcome.REJECTED)
                    .entity("user", keycloakUserId)
                    .email(normalizedEmail)
                    .field("roles", privilegedRoles)
                    .emit();
            throw new AuthException(AuthErrorCode.ROLE_NOT_PERMITTED,
                    "Privileged staff or administrator accounts are not permitted to authenticate as customers");
        }
    }

    private List<String> fetchKeycloakUserRoles(String adminToken, String keycloakUserId) {
        try {
            String response = restClient.get()
                    .uri(properties.adminUsersEndpoint() + "/" + keycloakUserId + "/role-mappings")
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (response == null || response.isBlank()) {
                LogContract.warn(log, LogDomain.SECURITY, "customer_keycloak_role_lookup_failed")
                        .outcome(LogOutcome.FAILED)
                        .entity("user", keycloakUserId)
                        .reason("Empty role mappings response from Keycloak")
                        .emit();
                throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE,
                        "Unable to verify Keycloak role mappings for customer authentication");
            }

            JsonNode root = objectMapper.readTree(response);
            if (root == null || !root.isObject()) {
                LogContract.warn(log, LogDomain.SECURITY, "customer_keycloak_role_lookup_failed")
                        .outcome(LogOutcome.FAILED)
                        .entity("user", keycloakUserId)
                        .reason("Malformed role mappings response from Keycloak")
                        .emit();
                throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE,
                        "Unable to verify Keycloak role mappings for customer authentication");
            }

            List<String> roles = new ArrayList<>();
            extractRoleNamesFromMappingsArray(root.path("realmMappings"), roles);

            JsonNode clientMappings = root.path("clientMappings");
            if (clientMappings.isObject()) {
                Iterator<JsonNode> clientNodes = clientMappings.elements();
                while (clientNodes.hasNext()) {
                    JsonNode clientNode = clientNodes.next();
                    extractRoleNamesFromMappingsArray(clientNode.path("mappings"), roles);
                }
            }
            return roles;
        } catch (AuthException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            LogContract.warn(log, LogDomain.SECURITY, "customer_keycloak_role_lookup_failed")
                    .outcome(LogOutcome.FAILED)
                    .entity("user", keycloakUserId)
                    .field("httpStatus", ex.getStatusCode())
                    .emit();
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE,
                    "Unable to verify Keycloak role mappings for customer authentication");
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.SECURITY, "customer_keycloak_role_lookup_failed")
                    .outcome(LogOutcome.FAILED)
                    .entity("user", keycloakUserId)
                    .cause(ex)
                    .emit();
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE,
                    "Unable to verify Keycloak role mappings for customer authentication");
        }
    }

    private void extractRoleNamesFromMappingsArray(JsonNode mappingsArray, List<String> roles) {
        if (mappingsArray == null || !mappingsArray.isArray()) {
            return;
        }
        for (JsonNode mapping : mappingsArray) {
            String roleName = mapping.path("name").asText(null);
            if (roleName != null && !roleName.isBlank()) {
                String trimmed = roleName.trim();
                if (!roles.contains(trimmed)) {
                    roles.add(trimmed);
                }
            }
        }
    }

    private boolean isPrivilegedCustomerRole(String rawRole) {
        if (rawRole == null || rawRole.isBlank()) {
            return false;
        }
        String normalized = rawRole.trim().toUpperCase(Locale.ROOT);
        if (normalized.startsWith(KeycloakClaimConstant.ROLE_PREFIX)) {
            normalized = normalized.substring(KeycloakClaimConstant.ROLE_PREFIX.length());
        }
        return UserRole.MANAGEMENT_ROLES.contains(normalized);
    }

    private boolean needsCustomerUpdate(JsonNode user, boolean hasCentralUserId, String centralUserId) {
        if (!user.path(OAuth2Constant.FIELD_EMAIL_VERIFIED).asBoolean(false)) {
            return true;
        }
        if (user.path("requiredActions").isArray() && !user.path("requiredActions").isEmpty()) {
            return true;
        }
        if (hasCentralUserId) {
            String current = user.path("attributes").path(CUSTOMER_CENTRAL_USER_ID_ATTRIBUTE).isArray()
                    ? user.path("attributes").path(CUSTOMER_CENTRAL_USER_ID_ATTRIBUTE).path(0).asText(null)
                    : null;
            if (!centralUserId.equals(current)) {
                return true;
            }
        }
        return false;
    }

    private void updateCustomerUser(
            String adminToken,
            String keycloakUserId,
            JsonNode base,
            String normalizedEmail,
            String fullName,
            String centralUserId
    ) throws Exception {
        ObjectNode userPayload = objectMapper.createObjectNode();
        copyIfPresent(base, userPayload, OAuth2Constant.FIELD_USERNAME);
        copyIfPresent(base, userPayload, OAuth2Constant.FIELD_EMAIL);
        copyIfPresent(base, userPayload, OAuth2Constant.FIELD_FIRST_NAME);
        copyIfPresent(base, userPayload, OAuth2Constant.FIELD_LAST_NAME);
        userPayload.put(OAuth2Constant.FIELD_ENABLED,
                !base.has(OAuth2Constant.FIELD_ENABLED) || base.path(OAuth2Constant.FIELD_ENABLED).asBoolean(true));
        userPayload.put(OAuth2Constant.FIELD_EMAIL_VERIFIED, true);
        userPayload.set("requiredActions", objectMapper.createArrayNode());
        if (!userPayload.hasNonNull(OAuth2Constant.FIELD_USERNAME)
                || userPayload.path(OAuth2Constant.FIELD_USERNAME).asText("").isBlank()) {
            userPayload.put(OAuth2Constant.FIELD_USERNAME, normalizedEmail);
        }
        if (!userPayload.hasNonNull(OAuth2Constant.FIELD_EMAIL)
                || userPayload.path(OAuth2Constant.FIELD_EMAIL).asText("").isBlank()) {
            userPayload.put(OAuth2Constant.FIELD_EMAIL, normalizedEmail);
        }
        if (fullName != null && !fullName.isBlank()) {
            applyFullName(userPayload, fullName);
        }
        JsonNode baseAttributes = base.path("attributes");
        ObjectNode attributes = baseAttributes.isObject()
                ? ((ObjectNode) baseAttributes).deepCopy()
                : objectMapper.createObjectNode();
        if (centralUserId != null && !centralUserId.isBlank()) {
            var centralIdArray = objectMapper.createArrayNode();
            centralIdArray.add(centralUserId);
            attributes.set(CUSTOMER_CENTRAL_USER_ID_ATTRIBUTE, centralIdArray);
        }
        userPayload.set("attributes", attributes);

        restClient.put()
                .uri(properties.adminUsersEndpoint() + "/" + keycloakUserId)
                .header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(userPayload))
                .retrieve()
                .toBodilessEntity();
    }

    private void copyIfPresent(JsonNode source, ObjectNode target, String field) {
        JsonNode value = source.get(field);
        if (value != null && !value.isNull()) {
            target.set(field, value.deepCopy());
        }
    }

    private void applyFullName(ObjectNode userPayload, String fullName) {
        String firstName = "Customer";
        String lastName = "";
        if (fullName != null && !fullName.isBlank()) {
            String[] parts = fullName.trim().split("\\s+", 2);
            firstName = parts[0];
            lastName = parts.length > 1 ? parts[1] : "";
        }
        userPayload.put(OAuth2Constant.FIELD_FIRST_NAME, firstName);
        userPayload.put(OAuth2Constant.FIELD_LAST_NAME, lastName);
    }

    private String extractIdFromLocation(URI location) {
        if (location == null) {
            return null;
        }
        String path = location.getPath();
        if (path == null || path.isBlank()) {
            return null;
        }
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /**
     * Obtains official Keycloak tokens for a verified customer (END_USER)
     * using Keycloak token orchestration, ensuring Keycloak manages centralized token lifecycle and signing.
     *
     * @param email         customer email address
     * @param centralUserId the user's primary key in central__users
     * @return {@link AuthTokenResponse} with valid tokens
     */
    public AuthTokenResponse issueCustomerTokens(String email, String centralUserId) {
        if (email == null || email.isBlank()) {
            throw new AuthException(AuthErrorCode.INVALID_CREDENTIALS, "Customer contact must not be blank");
        }

        // 1. Admin credentials for user lookup and ephemeral password reset.
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            LogContract.debug(log, LogDomain.AUTH, "customer_token_offline")
                    .outcome(LogOutcome.DEGRADED)
                    .email(email)
                    .emit();
            return offlineCustomerTokens(email, centralUserId);
        }

        String normalizedEmail = email.trim().toLowerCase();

        try {
            // 2. Resolve (or sync) the customer's Keycloak user.
            JsonNode user = findKeycloakUser(adminToken, normalizedEmail);
            if (user == null) {
                syncCustomerIdentity(normalizedEmail, null, centralUserId);
                user = findKeycloakUser(adminToken, normalizedEmail);
            }
            if (user == null) {
                throw new AuthException(AuthErrorCode.INVALID_CREDENTIALS,
                        "Customer identity could not be resolved in Keycloak");
            }
            if (!user.path(OAuth2Constant.FIELD_ENABLED).asBoolean(true)) {
                LogContract.warn(log, LogDomain.AUTH, "customer_blocked_keycloak")
                        .outcome(LogOutcome.REJECTED)
                        .email(normalizedEmail)
                        .emit();
                throw new AuthException(AuthErrorCode.USER_BLOCKED, "Customer account is disabled in Keycloak");
            }

            String keycloakUserId = user.path(OAuth2Constant.FIELD_ID).asText(null);
            String keycloakUsername = user.path(OAuth2Constant.FIELD_USERNAME).asText(null);
            if (keycloakUsername == null || keycloakUsername.isBlank()) {
                keycloakUsername = normalizedEmail;
            }
            if (keycloakUserId == null || keycloakUserId.isBlank()) {
                throw new AuthException(AuthErrorCode.INVALID_CREDENTIALS,
                        "Customer identity in Keycloak is missing its user identifier");
            }

            assertNotPrivilegedKeycloakUser(adminToken, keycloakUserId, normalizedEmail);

            // 3. Set a fresh, cryptographically random ephemeral password for this login only.
            String ephemeralPassword = generateEphemeralPassword();
            resetUserPassword(adminToken, keycloakUserId, ephemeralPassword);

            // 4. Direct Access Grant (grant_type=password) as the real customer user.
            MultiValueMap<String, String> formData = new LinkedMultiValueMap<>();
            formData.add(OAuth2Constant.PARAM_GRANT_TYPE, OAuth2Constant.GRANT_TYPE_PASSWORD);
            formData.add(OAuth2Constant.PARAM_CLIENT_ID, properties.clientId());
            if (properties.clientSecret() != null && !properties.clientSecret().isBlank()) {
                formData.add(OAuth2Constant.PARAM_CLIENT_SECRET, properties.clientSecret());
            }
            formData.add("username", keycloakUsername);
            formData.add("password", ephemeralPassword);
            formData.add(OAuth2Constant.PARAM_SCOPE,
                    OAuth2Constant.SCOPE_OPENID + " profile email");

            String responseBody = requestCustomerToken(formData);

            if (responseBody == null || responseBody.isBlank()) {
                throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Empty token response received from Keycloak");
            }

            JsonNode tokenJson = objectMapper.readTree(responseBody);
            String accessToken = tokenJson.path(OAuth2Constant.FIELD_ACCESS_TOKEN).asText(null);
            String refreshToken = tokenJson.path(OAuth2Constant.FIELD_REFRESH_TOKEN).asText(null);
            String idToken = tokenJson.path(OAuth2Constant.FIELD_ID_TOKEN).asText(null);
            Long expiresIn = tokenJson.has(OAuth2Constant.FIELD_EXPIRES_IN)
                    ? tokenJson.path(OAuth2Constant.FIELD_EXPIRES_IN).asLong()
                    : 3600L;
            // 30-day session identifier validity (30 * 24 * 3600 = 2592000s) as specified in REQ-AUTH-07
            Long refreshExpiresIn = 2592000L;
            String tokenType = tokenJson.path(OAuth2Constant.FIELD_TOKEN_TYPE).asText(OAuth2Constant.TOKEN_TYPE_BEARER);

            if (accessToken == null || accessToken.isBlank()) {
                throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Access token missing in Keycloak response");
            }

            return parseAndValidateCustomerToken(
                    accessToken, refreshToken, idToken, expiresIn, refreshExpiresIn, tokenType, centralUserId, normalizedEmail);
        } catch (AuthException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            // Real Keycloak 4xx/5xx responses must surface as provider errors, never be masked by a mock session.
            LogContract.warn(log, LogDomain.AUTH, "customer_token_request")
                    .outcome(LogOutcome.REJECTED)
                    .field("httpStatus", ex.getStatusCode())
                    .email(normalizedEmail)
                    .emit();
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE,
                    "Authentication provider rejected the customer token request");
        } catch (ResourceAccessException ex) {
            // Network/offline fallback only: Keycloak unreachable.
            LogContract.warn(log, LogDomain.AUTH, "customer_token_fallback")
                    .outcome(LogOutcome.DEGRADED)
                    .email(normalizedEmail)
                    .cause(ex)
                    .emit();
            return offlineCustomerTokens(email, centralUserId);
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "customer_token_fallback")
                    .outcome(LogOutcome.DEGRADED)
                    .email(normalizedEmail)
                    .cause(ex)
                    .emit();
            return offlineCustomerTokens(email, centralUserId);
        }
    }

    /**
     * Posts a password-grant form to Keycloak.
     * <p>
     * The spec-required scope is {@code openid profile email}. Some realms do not register the
     * standard {@code profile}/{@code email} client scopes, in which case Keycloak answers
     * {@code invalid_scope}. In that case only, retry with {@code openid} so customer login keeps
     * working; every other 4xx/5xx still surfaces as a provider error.
     */
    private String requestCustomerToken(MultiValueMap<String, String> formData) {
        try {
            return postTokenForm(formData);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 400 && isInvalidScopeError(ex.getResponseBodyAsString())) {
                MultiValueMap<String, String> fallback = new LinkedMultiValueMap<>(formData);
                fallback.set(OAuth2Constant.PARAM_SCOPE, OAuth2Constant.SCOPE_OPENID);
                LogContract.debug(log, LogDomain.AUTH, "customer_token_scope_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .reason("Realm does not expose profile/email client scopes")
                        .emit();
                return postTokenForm(fallback);
            }
            throw ex;
        }
    }

    private String postTokenForm(MultiValueMap<String, String> formData) {
        return restClient.post()
                .uri(properties.tokenEndpoint())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(formData)
                .retrieve()
                .body(String.class);
    }

    /**
     * Generates a 32-byte cryptographically random password, Base64URL-encoded without padding.
     */
    private String generateEphemeralPassword() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Resets a Keycloak user's password to the given non-temporary ephemeral value via the Admin API.
     */
    private void resetUserPassword(String adminToken, String keycloakUserId, String ephemeralPassword) throws Exception {
        revokeDashboardStreamSessions(keycloakUserId);
        var payload = objectMapper.createObjectNode();
        payload.put("type", "password");
        payload.put("value", ephemeralPassword);
        payload.put("temporary", false);

        restClient.put()
                .uri(properties.adminUsersEndpoint() + "/" + keycloakUserId + "/reset-password")
                .header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(payload))
                .retrieve()
                .toBodilessEntity();
    }

    /**
     * Safe fallback session for offline/development environments where Keycloak is unreachable.
     * 30-day session validity per REQ-AUTH-07.
     */
    private AuthTokenResponse offlineCustomerTokens(String email, String centralUserId) {
        return AuthTokenResponse.builder()
                .accessToken("mock-keycloak-customer-access-token-" + email)
                .refreshToken("mock-keycloak-customer-refresh-token-" + email)
                .idToken(null)
                .expiresIn(3600L)
                .refreshExpiresIn(2592000L)
                .tokenType(OAuth2Constant.TOKEN_TYPE_BEARER)
                .userId(centralUserId)
                .email(email)
                .roles(List.of(UserRole.END_USER_VALUE))
                .primaryRole(UserRole.END_USER_VALUE)
                .tenantCode(null)
                .targetDashboardUrl(DashboardRouteConstant.CUSTOMER_DASHBOARD)
                .build();
    }

    /**
     * Decodes a customer access token payload, verifies it is a genuine per-user token carrying
     * the END_USER client/realm role, and constructs the customer {@link AuthTokenResponse}.
     * The resolved user ID prefers the {@code central_user_id} claim so it always matches
     * {@code central__users.id}.
     */
    public AuthTokenResponse parseAndValidateCustomerToken(
            String accessToken,
            String refreshToken,
            String idToken,
            Long expiresIn,
            Long refreshExpiresIn,
            String tokenType,
            String centralUserId,
            String fallbackEmail
    ) {
        try {
            String[] parts = accessToken.split("\\.");
            if (parts.length < 2) {
                throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Malformed customer JWT structure");
            }

            byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode payload = objectMapper.readTree(new String(decoded, StandardCharsets.UTF_8));

            String subject = payload.path(OAuth2Constant.FIELD_SUB).asText(null);

            // Reject service-account tokens: these are not real customer identities.
            if (subject == null || subject.isBlank() || subject.startsWith("service-account-")) {
                LogContract.warn(log, LogDomain.SECURITY, "customer_token_not_user")
                        .outcome(LogOutcome.REJECTED)
                        .emit();
                throw new AuthException(AuthErrorCode.INVALID_TOKEN,
                        "Customer access token does not represent a per-user Keycloak identity");
            }

            List<String> roles = extractRoles(payload);
            List<String> privilegedRoles = roles.stream()
                    .filter(this::isPrivilegedCustomerRole)
                    .toList();
            if (!privilegedRoles.isEmpty()) {
                LogContract.warn(log, LogDomain.SECURITY, "customer_token_privileged_role_rejected")
                        .outcome(LogOutcome.REJECTED)
                        .entity("user", subject)
                        .field("roles", roles)
                        .emit();
                throw new AuthException(AuthErrorCode.ROLE_NOT_PERMITTED,
                        "Privileged staff or administrator accounts are not permitted to authenticate as customers");
            }
            if (!roles.contains(UserRole.END_USER_VALUE)) {
                LogContract.warn(log, LogDomain.SECURITY, "customer_token_role_missing")
                        .outcome(LogOutcome.REJECTED)
                        .entity("user", subject)
                        .field("roles", roles)
                        .emit();
                throw new AuthException(AuthErrorCode.ROLE_NOT_PERMITTED,
                        "Customer access token is missing the END_USER role");
            }

            String centralUserIdClaim = payload.hasNonNull(CUSTOMER_CENTRAL_USER_ID_ATTRIBUTE)
                    ? payload.path(CUSTOMER_CENTRAL_USER_ID_ATTRIBUTE).asText(null)
                    : null;
            // The token's central_user_id is the authoritative link. If it disagrees with the
            // identity we just issued tokens for, reject rather than silently trusting either value.
            if (centralUserIdClaim != null && !centralUserIdClaim.isBlank()
                    && centralUserId != null && !centralUserId.isBlank()
                    && !centralUserIdClaim.equals(centralUserId)) {
                LogContract.warn(log, LogDomain.SECURITY, "customer_token_central_user_mismatch")
                        .outcome(LogOutcome.REJECTED)
                        .entity("user", subject)
                        .emit();
                throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE,
                        "Customer token central_user_id does not match the authenticated customer");
            }
            String resolvedUserId;
            if (centralUserIdClaim != null && !centralUserIdClaim.isBlank()) {
                resolvedUserId = centralUserIdClaim;
            } else if (centralUserId != null && !centralUserId.isBlank()) {
                resolvedUserId = centralUserId;
            } else {
                resolvedUserId = subject;
            }

            String email = payload.hasNonNull(OAuth2Constant.FIELD_EMAIL)
                    ? payload.path(OAuth2Constant.FIELD_EMAIL).asText()
                    : fallbackEmail;

            return AuthTokenResponse.builder()
                    .accessToken(accessToken)
                    .refreshToken(refreshToken)
                    .idToken(idToken)
                    .expiresIn(expiresIn)
                    .refreshExpiresIn(refreshExpiresIn)
                    .tokenType(tokenType != null ? tokenType : OAuth2Constant.TOKEN_TYPE_BEARER)
                    .userId(resolvedUserId)
                    .email(email != null ? email : fallbackEmail)
                    .roles(roles)
                    .primaryRole(UserRole.END_USER_VALUE)
                    .tenantCode(null)
                    .targetDashboardUrl(DashboardRouteConstant.CUSTOMER_DASHBOARD)
                    .build();
        } catch (AuthException ex) {
            throw ex;
        } catch (Exception ex) {
            LogContract.error(log, LogDomain.AUTH, "customer_token_parse")
                    .outcome(LogOutcome.FAILED)
                    .causeWithStack(ex)
                    .emit();
            throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Failed to decode customer JWT claims");
        }
    }

    private List<String> extractRoles(JsonNode payload) {
        List<String> roles = new ArrayList<>();

        // 1. Client roles from resource_access (primary for NextTurn client roles)
        JsonNode resourceAccessNode = payload.path(KeycloakClaimConstant.RESOURCE_ACCESS_CLAIM);
        String targetClientId = properties.clientId() != null ? properties.clientId() : KeycloakClaimConstant.DEFAULT_CLIENT_ID;
        extractRolesFromNode(resourceAccessNode.path(targetClientId).path(KeycloakClaimConstant.ROLES_CLAIM), roles);

        String azp = payload.path(KeycloakClaimConstant.AZP_CLAIM).asText(null);
        if (azp != null && !azp.equalsIgnoreCase(targetClientId)) {
            extractRolesFromNode(resourceAccessNode.path(azp).path(KeycloakClaimConstant.ROLES_CLAIM), roles);
        }

        // 2. Realm roles as fallback
        extractRolesFromNode(payload.path(KeycloakClaimConstant.REALM_ACCESS_CLAIM).path(KeycloakClaimConstant.ROLES_CLAIM), roles);

        return roles;
    }

    private void extractRolesFromNode(JsonNode rolesNode, List<String> roles) {
        if (rolesNode.isArray()) {
            for (JsonNode r : rolesNode) {
                String role = r.asText().trim();
                if (role.startsWith(KeycloakClaimConstant.ROLE_PREFIX)) {
                    role = role.substring(KeycloakClaimConstant.ROLE_PREFIX.length());
                }
                if (!role.isBlank() && !roles.contains(role)) {
                    roles.add(role);
                }
            }
        }
    }

    private String extractTenantCode(JsonNode payload) {
        if (payload.hasNonNull(TenantClaimConstant.TENANT_CODE_CLAIM)) {
            return payload.path(TenantClaimConstant.TENANT_CODE_CLAIM).asText().trim();
        }
        if (payload.hasNonNull(TenantClaimConstant.TENANT_ID_CLAIM)) {
            return payload.path(TenantClaimConstant.TENANT_ID_CLAIM).asText().trim();
        }
        if (payload.hasNonNull(TenantClaimConstant.ORGANIZATION_CLAIM)) {
            JsonNode org = payload.path(TenantClaimConstant.ORGANIZATION_CLAIM);
            if (org.isTextual()) {
                return org.asText().trim();
            } else if (org.isArray() && !org.isEmpty()) {
                JsonNode first = org.get(0);
                if (first.isTextual()) {
                    return first.asText().trim();
                } else if (first.isObject()) {
                    if (first.hasNonNull("alias")) return first.path("alias").asText().trim();
                    if (first.hasNonNull("name")) return first.path("name").asText().trim();
                    if (first.hasNonNull("id")) return first.path("id").asText().trim();
                }
            } else if (org.isObject()) {
                if (org.hasNonNull("alias")) return org.path("alias").asText().trim();
                if (org.hasNonNull("name")) return org.path("name").asText().trim();
                if (org.hasNonNull("id")) return org.path("id").asText().trim();
                Iterator<String> fieldNames = org.fieldNames();
                if (fieldNames.hasNext()) {
                    return fieldNames.next();
                }
            }
        }
        return null;
    }

    private boolean isInvalidScopeError(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return false;
        }
        try {
            return "invalid_scope".equals(objectMapper.readTree(responseBody).path("error").asText());
        } catch (Exception ignored) {
            return false;
        }
    }

    private String extractErrorDescription(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode errorJson = objectMapper.readTree(responseBody);
            if (errorJson.hasNonNull("error_description")) {
                return errorJson.path("error_description").asText();
            }
            if (errorJson.hasNonNull("error")) {
                return errorJson.path("error").asText();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Checks if an organization with the given tenant code already exists in Keycloak (REQ-TNT-01).
     *
     * @param tenantCode unique tenant code
     * @return {@code true} if organization exists in Keycloak, {@code false} otherwise
     */
    public boolean organizationExists(String tenantCode) {
        if (tenantCode == null || tenantCode.isBlank()) {
            return false;
        }
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            return false;
        }

        try {
            String orgsUrl = properties.adminOrganizationsEndpoint();
            String searchUrl = orgsUrl + "?search=" + tenantCode.trim().toLowerCase();
            String searchResponse = restClient.get()
                    .uri(searchUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (searchResponse != null && !searchResponse.isBlank()) {
                JsonNode orgsList = objectMapper.readTree(searchResponse);
                if (orgsList.isArray()) {
                    for (JsonNode org : orgsList) {
                        if (tenantCode.equalsIgnoreCase(org.path("name").asText(null)) ||
                                tenantCode.equalsIgnoreCase(org.path("alias").asText(null))) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_org_check")
                    .outcome(LogOutcome.DEGRADED)
                    .tenant(tenantCode)
                    .cause(ex)
                    .emit();
        }
        return false;
    }

    /**
     * Explicitly provisions a brand-new Keycloak Organization for a new tenant facility (REQ-TNT-01).
     *
     * @param tenantCode unique tenant code
     * @param tenantName clinic display name
     * @return Keycloak internal organization UUID
     */
    public String createOrganization(String tenantCode, String tenantName) {
        return createOrganization(tenantCode, tenantName, true);
    }

    /**
     * Explicitly provisions a brand new Organization in Keycloak (REQ-TNT-01, REQ-TNT-05).
     *
     * @param tenantCode unique tenant code
     * @param tenantName clinic display name
     * @param enabled    whether organization is immediately active or staged (e.g. pending approval)
     * @return Keycloak internal organization UUID
     */
    public String createOrganization(String tenantCode, String tenantName, boolean enabled) {
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_mock_org")
                    .tenant(tenantCode)
                    .emit();
            return "mock-org-" + tenantCode;
        }

        String orgsUrl = properties.adminOrganizationsEndpoint();
        var orgPayload = objectMapper.createObjectNode();
        orgPayload.put("name", tenantCode);
        orgPayload.put("alias", tenantCode);
        orgPayload.put("description", tenantName != null && !tenantName.isBlank() ? tenantName : tenantCode);
        orgPayload.put("enabled", enabled);

        try {
            var postResponse = restClient.post()
                    .uri(orgsUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(orgPayload))
                    .retrieve()
                    .toBodilessEntity();

            URI location = postResponse.getHeaders().getLocation();
            if (location != null) {
                String path = location.getPath();
                return path.substring(path.lastIndexOf('/') + 1);
            }

            String searchUrl = orgsUrl + "?search=" + tenantCode;
            String verifyResponse = restClient.get()
                    .uri(searchUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);
            if (verifyResponse != null && !verifyResponse.isBlank()) {
                JsonNode list = objectMapper.readTree(verifyResponse);
                if (list.isArray() && !list.isEmpty()) {
                    return list.get(0).path("id").asText(null);
                }
            }
            throw new IllegalStateException("Keycloak did not return an organization ID for [" + tenantCode + "]");
        } catch (Exception ex) {
            LogContract.error(log, LogDomain.AUTH, "keycloak_org_create")
                    .outcome(LogOutcome.FAILED)
                    .tenant(tenantCode)
                    .causeWithStack(ex)
                    .emit();
            throw new RuntimeException("Failed to create Keycloak organization for tenant [" + tenantCode + "]: " + ex.getMessage(), ex);
        }
    }

    /**
     * Deletes an organization in Keycloak during transaction rollback compensation (REQ-TNT-01).
     *
     * @param orgId Keycloak organization UUID
     */
    public void deleteOrganizationInKeycloak(String orgId) {
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-") || orgId == null || orgId.startsWith("mock-")) {
            return;
        }

        try {
            String orgUrl = properties.adminOrganizationsEndpoint() + "/" + orgId;
            restClient.delete()
                    .uri(orgUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .toBodilessEntity();
            LogContract.info(log, LogDomain.AUTH, "keycloak_org_deleted")
                    .outcome(LogOutcome.SUCCESS)
                    .entity("org", orgId)
                    .reason("Rollback compensation")
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_org_delete")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("org", orgId)
                    .cause(ex)
                    .emit();
        }
    }

    /**
     * Resolves or provisions a Keycloak Organization for a tenant facility.
     *
     * @param tenantCode unique tenant code
     * @param tenantName clinic display name
     * @return Keycloak internal organization UUID
     */
    public String ensureOrganizationExists(String tenantCode, String tenantName) {
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_mock_org")
                    .tenant(tenantCode)
                    .emit();
            return "mock-org-" + tenantCode;
        }

        try {
            String orgsUrl = properties.adminOrganizationsEndpoint();
            String searchUrl = orgsUrl + "?search=" + tenantCode;
            String searchResponse = restClient.get()
                    .uri(searchUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (searchResponse != null && !searchResponse.isBlank()) {
                JsonNode orgsList = objectMapper.readTree(searchResponse);
                if (orgsList.isArray()) {
                    for (JsonNode org : orgsList) {
                        if (tenantCode.equalsIgnoreCase(org.path("name").asText(null)) ||
                                tenantCode.equalsIgnoreCase(org.path("alias").asText(null))) {
                            return org.path("id").asText(null);
                        }
                    }
                }
            }

            var orgPayload = objectMapper.createObjectNode();
            orgPayload.put("name", tenantCode);
            orgPayload.put("alias", tenantCode);
            orgPayload.put("description", tenantName != null && !tenantName.isBlank() ? tenantName : tenantCode);
            orgPayload.put("enabled", true);

            var postResponse = restClient.post()
                    .uri(orgsUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(orgPayload))
                    .retrieve()
                    .toBodilessEntity();

            URI location = postResponse.getHeaders().getLocation();
            if (location != null) {
                String path = location.getPath();
                return path.substring(path.lastIndexOf('/') + 1);
            }

            String verifyResponse = restClient.get()
                    .uri(searchUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);
            if (verifyResponse != null && !verifyResponse.isBlank()) {
                JsonNode list = objectMapper.readTree(verifyResponse);
                if (list.isArray() && !list.isEmpty()) {
                    return list.get(0).path("id").asText(null);
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_org_manage_fallback")
                    .outcome(LogOutcome.DEGRADED)
                    .tenant(tenantCode)
                    .cause(ex)
                    .emit();
        }

        return "mock-org-" + tenantCode;
    }

    /**
     * Checks if a user already exists in Keycloak with the given email (REQ-TNT-01).
     *
     * @param email user email to check
     * @return {@code true} if user already exists in Keycloak, {@code false} otherwise
     */
    public boolean userExistsByEmail(String email) {
        if (email == null || email.isBlank()) {
            return false;
        }
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            return false;
        }

        try {
            String adminUsersUrl = properties.adminUsersEndpoint();
            String normalizedEmail = email.trim().toLowerCase();
            String searchUrl = adminUsersUrl + "?email=" + normalizedEmail + "&exact=true";
            String searchResponse = restClient.get()
                    .uri(searchUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (searchResponse != null && !searchResponse.isBlank()) {
                JsonNode usersList = objectMapper.readTree(searchResponse);
                return usersList.isArray() && !usersList.isEmpty();
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_user_lookup")
                    .outcome(LogOutcome.DEGRADED)
                    .email(email)
                    .cause(ex)
                    .emit();
        }
        return false;
    }

    /**
     * Provisions an encounter staff member in Keycloak:
     * 1. Creates user with tenant_code attribute.
     * 2. Sets temporary password if provided, or configures UPDATE_PASSWORD required action.
     * 3. Assigns COUNTER_STAFF or TENANT_ADMIN client role for nextturn-backend.
     *
     * @param tenantCode tenant code
     * @param email      staff email
     * @param fullName   staff full name
     * @param password   optional initial password
     * @param role       functional staff role
     * @return Keycloak internal user ID
     */
    public String createStaffUser(String tenantCode, String email, String fullName, String password, StaffRole role) {
        return createStaffUser(tenantCode, email, fullName, password, role, true);
    }

    /**
     * Provisions a Keycloak staff user for a tenant organization (REQ-TNT-01, REQ-TNT-05).
     *
     * @param tenantCode clinic tenant code
     * @param email      staff email address
     * @param fullName   staff full name
     * @param password   optional initial password
     * @param role       functional staff role
     * @param enabled    whether user account is immediately active or staged (e.g. pending approval)
     * @return Keycloak internal user ID
     */
    public String createStaffUser(String tenantCode, String email, String fullName, String password, StaffRole role, boolean enabled) {
        if (role == StaffRole.SPECIALIST) {
            LogContract.info(log, LogDomain.STAFF, "keycloak_staff_provision_skipped")
                    .outcome(LogOutcome.SKIPPED)
                    .email(email)
                    .reason("SPECIALIST is internal roster-only")
                    .emit();
            return null;
        }

        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_mock_staff_user")
                    .email(email)
                    .emit();
            return UUID.randomUUID().toString();
        }

        String adminUsersUrl = properties.adminUsersEndpoint();
        String normalizedEmail = email.trim().toLowerCase();

        try {
            String searchUrl = adminUsersUrl + "?email=" + normalizedEmail + "&exact=true";
            String searchResponse = restClient.get()
                    .uri(searchUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            String keycloakUserId = null;
            if (searchResponse != null && !searchResponse.isBlank()) {
                JsonNode usersList = objectMapper.readTree(searchResponse);
                if (usersList.isArray() && !usersList.isEmpty()) {
                    keycloakUserId = usersList.get(0).path(OAuth2Constant.FIELD_ID).asText(null);
                }
            }

            if (keycloakUserId == null) {
                String firstName = "Staff";
                String lastName = "Member";
                if (fullName != null && !fullName.isBlank()) {
                    String[] parts = fullName.trim().split("\\s+", 2);
                    firstName = parts[0];
                    lastName = parts.length > 1 ? parts[1] : "";
                }

                var userPayload = objectMapper.createObjectNode();
                userPayload.put(OAuth2Constant.FIELD_USERNAME, normalizedEmail);
                userPayload.put(OAuth2Constant.FIELD_EMAIL, normalizedEmail);
                userPayload.put(OAuth2Constant.FIELD_FIRST_NAME, firstName);
                userPayload.put(OAuth2Constant.FIELD_LAST_NAME, lastName);
                userPayload.put(OAuth2Constant.FIELD_ENABLED, enabled);
                userPayload.put(OAuth2Constant.FIELD_EMAIL_VERIFIED, true);

                var attributesNode = objectMapper.createObjectNode();
                var tenantArray = objectMapper.createArrayNode();
                tenantArray.add(tenantCode);
                attributesNode.set(TenantClaimConstant.TENANT_CODE_CLAIM, tenantArray);
                userPayload.set("attributes", attributesNode);

                if (password != null && !password.isBlank()) {
                    var credsArray = objectMapper.createArrayNode();
                    var cred = objectMapper.createObjectNode();
                    cred.put("type", "password");
                    cred.put("value", password.trim());
                    cred.put("temporary", false);
                    credsArray.add(cred);
                    userPayload.set("credentials", credsArray);
                } else if (hasOrganizationIdp(null, tenantCode)) {
                    // When tenant uses an external Identity Provider (SSO), do NOT force UPDATE_PASSWORD
                    LogContract.info(log, LogDomain.AUTH, "keycloak_staff_sso_provision")
                            .outcome(LogOutcome.SUCCESS)
                            .tenant(tenantCode)
                            .email(normalizedEmail)
                            .emit();
                } else {
                    var credsArray = objectMapper.createArrayNode();
                    var cred = objectMapper.createObjectNode();
                    cred.put("type", "password");
                    cred.put("value", "Nextturn123!@#");
                    cred.put("temporary", true);
                    credsArray.add(cred);
                    userPayload.set("credentials", credsArray);

                    var actionsArray = objectMapper.createArrayNode();
                    actionsArray.add("UPDATE_PASSWORD");
                    userPayload.set("requiredActions", actionsArray);
                }

                var postResponse = restClient.post()
                        .uri(adminUsersUrl)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(objectMapper.writeValueAsString(userPayload))
                        .retrieve()
                        .toBodilessEntity();

                URI location = postResponse.getHeaders().getLocation();
                if (location != null) {
                    String path = location.getPath();
                    keycloakUserId = path.substring(path.lastIndexOf('/') + 1);
                } else {
                    String searchUrlByEmail = adminUsersUrl + "?email=" + normalizedEmail + "&exact=true";
                    String reSearch = restClient.get()
                            .uri(searchUrlByEmail)
                            .header("Authorization", "Bearer " + adminToken)
                            .retrieve()
                            .body(String.class);
                    if (reSearch != null && !reSearch.isBlank()) {
                        JsonNode list = objectMapper.readTree(reSearch);
                        if (list.isArray() && !list.isEmpty()) {
                            keycloakUserId = list.get(0).path(OAuth2Constant.FIELD_ID).asText(null);
                        }
                    }
                }
            }

            if (keycloakUserId != null) {
                String targetRole = (role == StaffRole.ADMIN) ? UserRole.TENANT_ADMIN_VALUE : UserRole.COUNTER_STAFF_VALUE;
                assignClientRoleToUser(adminToken, keycloakUserId, targetRole);
            }

            if (keycloakUserId == null) {
                LogContract.error(log, LogDomain.AUTH, "keycloak_staff_provision")
                        .outcome(LogOutcome.FAILED)
                        .email(normalizedEmail)
                        .emit();
                throw new SystemException(SystemErrorCode.INTERNAL_ERROR, "Failed to provision staff member in Keycloak IAM");
            }

            return keycloakUserId;
        } catch (BaseException ex) {
            throw ex;
        } catch (Exception ex) {
            LogContract.error(log, LogDomain.AUTH, "keycloak_staff_provision")
                    .outcome(LogOutcome.FAILED)
                    .email(email)
                    .causeWithStack(ex)
                    .emit();
            throw new SystemException(SystemErrorCode.INTERNAL_ERROR, "Keycloak staff user provisioning failed: " + ex.getMessage());
        }
    }

    public void assignClientRoleToUser(String adminToken, String userId, String roleName) {
        // A role change invalidates any Dashboard SSE credentials issued under the previous role.
        revokeDashboardStreamSessions(userId);
        try {
            String clientUuid = resolveClientUuid(adminToken, properties.clientId());
            if (clientUuid == null) {
                LogContract.warn(log, LogDomain.AUTH, "keycloak_client_lookup")
                        .outcome(LogOutcome.DEGRADED)
                        .field("clientId", properties.clientId())
                        .reason("Client UUID not found")
                        .emit();
                return;
            }

            String roleUrl = properties.adminClientsEndpoint() + "/" + clientUuid + "/roles/" + roleName;
            String roleResponse = restClient.get()
                    .uri(roleUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (roleResponse != null && !roleResponse.isBlank()) {
                JsonNode roleNode = objectMapper.readTree(roleResponse);
                var rolesArray = objectMapper.createArrayNode();
                rolesArray.add(roleNode);

                String mappingUrl = properties.adminUsersEndpoint() + "/" + userId + "/role-mappings/clients/" + clientUuid;
                restClient.post()
                        .uri(mappingUrl)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(objectMapper.writeValueAsString(rolesArray))
                        .retrieve()
                        .toBodilessEntity();

                LogContract.info(log, LogDomain.AUTH, "keycloak_role_assigned")
                        .outcome(LogOutcome.SUCCESS)
                        .entity("user", userId)
                        .field("role", roleName)
                        .emit();
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_role_assign")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("user", userId)
                    .field("role", roleName)
                    .cause(ex)
                    .emit();
        }
    }

    private String resolveClientUuid(String adminToken, String clientId) {
        try {
            String url = properties.adminClientsEndpoint() + "?clientId=" + clientId;
            String response = restClient.get()
                    .uri(url)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (response != null && !response.isBlank()) {
                JsonNode list = objectMapper.readTree(response);
                if (list.isArray() && !list.isEmpty()) {
                    return list.get(0).path(OAuth2Constant.FIELD_ID).asText(null);
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_client_uuid_resolve")
                    .outcome(LogOutcome.DEGRADED)
                    .field("clientId", clientId)
                    .cause(ex)
                    .emit();
        }
        return null;
    }

    public void addMemberToOrganization(String orgId, String keycloakUserId) {
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-") || orgId == null || keycloakUserId == null) {
            return;
        }

        try {
            String url = properties.adminOrganizationsEndpoint() + "/" + orgId + "/members";

            restClient.post()
                    .uri(url)
                    .header("Authorization", "Bearer " + adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(keycloakUserId))
                    .retrieve()
                    .toBodilessEntity();

            LogContract.info(log, LogDomain.AUTH, "keycloak_org_member_added")
                    .outcome(LogOutcome.SUCCESS)
                    .entity("user", keycloakUserId)
                    .field("orgId", orgId)
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_org_member_add")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("user", keycloakUserId)
                    .field("orgId", orgId)
                    .cause(ex)
                    .emit();
        }
    }

    /**
     * Updates organization enabled status in Keycloak (REQ-TNT-03).
     *
     * @param orgId   Keycloak organization UUID
     * @param enabled true to enable, false to suspend/disable
     */
    public void updateOrganizationStatus(String orgId, boolean enabled) {
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-") || orgId == null || orgId.startsWith("mock-")) {
            return;
        }

        try {
            String url = properties.adminOrganizationsEndpoint() + "/" + orgId;
            var payload = objectMapper.createObjectNode();
            payload.put("enabled", enabled);

            restClient.put()
                    .uri(url)
                    .header("Authorization", "Bearer " + adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(payload))
                    .retrieve()
                    .toBodilessEntity();

            LogContract.info(log, LogDomain.AUTH, "keycloak_org_status_updated")
                    .outcome(LogOutcome.SUCCESS)
                    .entity("org", orgId)
                    .field("enabled", enabled)
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_org_status_update")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("org", orgId)
                    .cause(ex)
                    .emit();
        }
    }

    /**
     * Retrieves all member user IDs belonging to a Keycloak Organization (REQ-TNT-03).
     *
     * @param orgId Keycloak organization UUID
     * @return list of member user IDs
     */
    public List<String> getOrganizationMemberUserIds(String orgId) {
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-") || orgId == null || orgId.startsWith("mock-")) {
            return Collections.emptyList();
        }

        try {
            String url = properties.adminOrganizationsEndpoint() + "/" + orgId + "/members";
            String response = restClient.get()
                    .uri(url)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (response != null && !response.isBlank()) {
                JsonNode list = objectMapper.readTree(response);
                if (list.isArray()) {
                    List<String> userIds = new ArrayList<>();
                    for (JsonNode member : list) {
                        String id = member.path("id").asText(null);
                        if (id != null && !id.isBlank()) {
                            userIds.add(id);
                        }
                    }
                    return userIds;
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_org_members_fetch")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("org", orgId)
                    .cause(ex)
                    .emit();
        }
        return Collections.emptyList();
    }

    /**
     * Terminates all active SSO sessions and revokes refresh tokens for a user in Keycloak (REQ-TNT-03).
     *
     * @param keycloakUserId user UUID
     */
    public void logoutUserInKeycloak(String keycloakUserId) {
        if (keycloakUserId == null || keycloakUserId.isBlank()) {
            return;
        }
        // Evict browser Dashboard SSE connections before any Keycloak I/O, so the mock/offline path still revokes.
        revokeDashboardStreamSessions(keycloakUserId);

        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-")) {
            return;
        }

        try {
            String logoutUrl = properties.adminUsersEndpoint() + "/" + keycloakUserId + "/logout";
            restClient.post()
                    .uri(logoutUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .toBodilessEntity();
            LogContract.info(log, LogDomain.AUTH, "keycloak_user_sessions_revoked")
                    .outcome(LogOutcome.SUCCESS)
                    .entity("user", keycloakUserId)
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_user_sessions_revoke")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("user", keycloakUserId)
                    .cause(ex)
                    .emit();
        }
    }

    /**
     * Suspends or reactivates an entire organization and all its affiliated staff in Keycloak (REQ-TNT-03).
     * <p>
     * When suspending (active = false):
     * 1. Sets organization enabled = false.
     * 2. Disables all member user accounts.
     * 3. Revokes all active JWT sessions and refresh tokens.
     * <p>
     * When reactivating (active = true):
     * 1. Sets organization enabled = true.
     * 2. Re-enables all member user accounts.
     *
     * @param orgId  Keycloak organization UUID
     * @param active true to activate, false to suspend
     */
    public void setOrganizationAndMembersActive(String orgId, boolean active) {
        if (orgId == null || orgId.isBlank()) {
            return;
        }

        updateOrganizationStatus(orgId, active);

        List<String> memberUserIds = getOrganizationMemberUserIds(orgId);
        for (String userId : memberUserIds) {
            updateUserStatusInKeycloak(userId, active);
            if (!active) {
                logoutUserInKeycloak(userId);
            }
        }
        LogContract.info(log, LogDomain.AUTH, "keycloak_org_members_transition")
                .outcome(LogOutcome.SUCCESS)
                .entity("org", orgId)
                .field("active", active)
                .field("memberCount", memberUserIds.size())
                .emit();
    }

    public void updateUserStatusInKeycloak(String keycloakUserId, boolean enabled) {
        // Revoke browser Dashboard SSE credentials before keycloak I/O so disabling always lands.
        if (!enabled && keycloakUserId != null && !keycloakUserId.isBlank()) {
            revokeDashboardStreamSessions(keycloakUserId);
        }
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-") || keycloakUserId == null) {
            return;
        }

        try {
            String url = properties.adminUsersEndpoint() + "/" + keycloakUserId;
            var payload = objectMapper.createObjectNode();
            payload.put(OAuth2Constant.FIELD_ENABLED, enabled);

            restClient.put()
                    .uri(url)
                    .header("Authorization", "Bearer " + adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(payload))
                    .retrieve()
                    .toBodilessEntity();

            LogContract.info(log, LogDomain.AUTH, "keycloak_user_status_updated")
                    .outcome(LogOutcome.SUCCESS)
                    .entity("user", keycloakUserId)
                    .field("enabled", enabled)
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_user_status_update")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("user", keycloakUserId)
                    .cause(ex)
                    .emit();
        }
    }

    public void deleteStaffUserInKeycloak(String orgId, String keycloakUserId) {
        // A deleted user must lose every Dashboard SSE connection, even in mock/offline mode.
        if (keycloakUserId != null && !keycloakUserId.isBlank()) {
            revokeDashboardStreamSessions(keycloakUserId);
        }
        String adminToken = getServiceAccountToken();
        if (adminToken == null || adminToken.startsWith("mock-") || keycloakUserId == null) {
            return;
        }

        try {
            if (orgId != null && !orgId.isBlank()) {
                String memberUrl = properties.adminOrganizationsEndpoint() + "/" + orgId + "/members/" + keycloakUserId;
                try {
                    restClient.delete()
                            .uri(memberUrl)
                            .header("Authorization", "Bearer " + adminToken)
                            .retrieve()
                            .toBodilessEntity();
                } catch (Exception ignored) {
                }
            }

            String userUrl = properties.adminUsersEndpoint() + "/" + keycloakUserId;
            restClient.delete()
                    .uri(userUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .toBodilessEntity();

            LogContract.info(log, LogDomain.AUTH, "keycloak_user_deleted")
                    .outcome(LogOutcome.SUCCESS)
                    .entity("user", keycloakUserId)
                    .field("orgId", orgId)
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_user_delete")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("user", keycloakUserId)
                    .cause(ex)
                    .emit();
        }
    }

    public TenantIdpResponse configureOrganizationIdp(String orgId, String tenantCode, ConfigureIdpRequest request) {
        String adminToken = getServiceAccountToken();
        String alias = "idp-" + tenantCode;

        if (adminToken == null || adminToken.startsWith("mock-")) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_mock_idp")
                    .tenant(tenantCode)
                    .field("alias", alias)
                    .emit();
            return TenantIdpResponse.builder()
                    .alias(alias)
                    .providerId(request.getProviderType().getKeycloakProviderId())
                    .displayName(request.getDisplayName())
                    .clientId(request.getClientId())
                    .emailDomains(List.of(request.getEmailDomain()))
                    .enabled(true)
                    .build();
        }

        try {
            String idpUrl = properties.adminIdentityProvidersEndpoint();
            var idpPayload = objectMapper.createObjectNode();
            idpPayload.put("alias", alias);
            idpPayload.put("displayName", request.getDisplayName());
            idpPayload.put("providerId", request.getProviderType().getKeycloakProviderId());
            idpPayload.put("enabled", true);
            idpPayload.put("trustEmail", true);
            idpPayload.put("storeToken", false);

            var configNode = objectMapper.createObjectNode();
            configNode.put("clientId", request.getClientId());
            configNode.put("clientSecret", request.getClientSecret());
            if (request.getDiscoveryUrl() != null && !request.getDiscoveryUrl().isBlank()) {
                configNode.put("discoveryUrl", request.getDiscoveryUrl().trim());
            }
            idpPayload.set("config", configNode);

            try {
                restClient.post()
                        .uri(idpUrl)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(objectMapper.writeValueAsString(idpPayload))
                        .retrieve()
                        .toBodilessEntity();
            } catch (RestClientResponseException ex) {
                if (ex.getStatusCode().value() == 409) {
                    restClient.put()
                            .uri(idpUrl + "/" + alias)
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(objectMapper.writeValueAsString(idpPayload))
                            .retrieve()
                            .toBodilessEntity();
                } else {
                    throw ex;
                }
            }

            if (orgId != null && !orgId.isBlank()) {
                String orgIdpUrl = properties.adminOrganizationsEndpoint() + "/" + orgId + "/identity-providers";
                var linkPayload = objectMapper.createObjectNode();
                linkPayload.put("alias", alias);

                try {
                    restClient.post()
                            .uri(orgIdpUrl)
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(objectMapper.writeValueAsString(linkPayload))
                            .retrieve()
                            .toBodilessEntity();
                } catch (Exception ex) {
                    LogContract.debug(log, LogDomain.AUTH, "keycloak_idp_link_note")
                            .cause(ex)
                            .emit();
                }

                if (request.getEmailDomain() != null && !request.getEmailDomain().isBlank()) {
                    String domainUrl = properties.adminOrganizationsEndpoint() + "/" + orgId + "/domains";
                    var domainPayload = objectMapper.createObjectNode();
                    domainPayload.put("name", request.getEmailDomain().trim().toLowerCase());

                    try {
                        restClient.post()
                                .uri(domainUrl)
                                .header("Authorization", "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(objectMapper.writeValueAsString(domainPayload))
                                .retrieve()
                                .toBodilessEntity();
                    } catch (Exception ex) {
                        LogContract.debug(log, LogDomain.AUTH, "keycloak_org_domain_note")
                                .cause(ex)
                                .emit();
                    }
                }
            }

            return TenantIdpResponse.builder()
                    .alias(alias)
                    .providerId(request.getProviderType().getKeycloakProviderId())
                    .displayName(request.getDisplayName())
                    .clientId(request.getClientId())
                    .emailDomains(List.of(request.getEmailDomain()))
                    .enabled(true)
                    .build();
        } catch (Exception ex) {
            LogContract.error(log, LogDomain.AUTH, "keycloak_idp_configure")
                    .outcome(LogOutcome.FAILED)
                    .tenant(tenantCode)
                    .causeWithStack(ex)
                    .emit();
            throw new AdminException(AdminErrorCode.IDP_CONFIGURATION_FAILED, "Failed to configure Keycloak Identity Provider: " + ex.getMessage());
        }
    }

    public TenantIdpResponse getOrganizationIdp(String orgId, String tenantCode) {
        String adminToken = getServiceAccountToken();
        String alias = "idp-" + tenantCode;

        if (adminToken == null || adminToken.startsWith("mock-")) {
            return null;
        }

        try {
            String idpUrl = properties.adminIdentityProvidersEndpoint() + "/" + alias;
            String response = restClient.get()
                    .uri(idpUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .body(String.class);

            if (response != null && !response.isBlank()) {
                JsonNode json = objectMapper.readTree(response);
                String providerId = json.path("providerId").asText("oidc");
                String displayName = json.path("displayName").asText(alias);
                boolean enabled = json.path("enabled").asBoolean(true);
                String clientId = json.path("config").path("clientId").asText("");

                List<String> domains = new ArrayList<>();
                if (orgId != null && !orgId.isBlank()) {
                    String domainUrl = properties.adminOrganizationsEndpoint() + "/" + orgId + "/domains";
                    try {
                        String domainResp = restClient.get()
                                .uri(domainUrl)
                                .header("Authorization", "Bearer " + adminToken)
                                .retrieve()
                                .body(String.class);
                        if (domainResp != null && !domainResp.isBlank()) {
                            JsonNode domainList = objectMapper.readTree(domainResp);
                            if (domainList.isArray()) {
                                for (JsonNode d : domainList) {
                                    domains.add(d.path("name").asText());
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }

                return TenantIdpResponse.builder()
                        .alias(alias)
                        .providerId(providerId)
                        .displayName(displayName)
                        .clientId(clientId)
                        .emailDomains(domains)
                        .enabled(enabled)
                        .build();
            }
        } catch (Exception ex) {
            LogContract.debug(log, LogDomain.AUTH, "keycloak_idp_fetch_note")
                    .field("alias", alias)
                    .cause(ex)
                    .emit();
        }

        return null;
    }

    public boolean hasOrganizationIdp(String orgId, String tenantCode) {
        if (tenantCode == null || tenantCode.isBlank()) {
            return false;
        }
        try {
            return getOrganizationIdp(orgId, tenantCode.trim().toLowerCase()) != null;
        } catch (Exception ex) {
            return false;
        }
    }

    public void removeOrganizationIdp(String orgId, String tenantCode) {
        String adminToken = getServiceAccountToken();
        String alias = "idp-" + tenantCode;

        if (adminToken == null || adminToken.startsWith("mock-")) {
            return;
        }

        try {
            if (orgId != null && !orgId.isBlank()) {
                String orgIdpUrl = properties.adminOrganizationsEndpoint() + "/" + orgId + "/identity-providers/" + alias;
                try {
                    restClient.delete()
                            .uri(orgIdpUrl)
                            .header("Authorization", "Bearer " + adminToken)
                            .retrieve()
                            .toBodilessEntity();
                } catch (Exception ignored) {
                }
            }

            String idpUrl = properties.adminIdentityProvidersEndpoint() + "/" + alias;
            restClient.delete()
                    .uri(idpUrl)
                    .header("Authorization", "Bearer " + adminToken)
                    .retrieve()
                    .toBodilessEntity();

            LogContract.info(log, LogDomain.AUTH, "keycloak_idp_deleted")
                    .outcome(LogOutcome.SUCCESS)
                    .field("alias", alias)
                    .emit();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.AUTH, "keycloak_idp_delete")
                    .outcome(LogOutcome.FAILED)
                    .field("alias", alias)
                    .cause(ex)
                    .emit();
            throw new AdminException(AdminErrorCode.IDP_CONFIGURATION_FAILED, "Failed to remove Identity Provider: " + ex.getMessage());
        }
    }
}
