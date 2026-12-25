package com.nextturn.infrastructure.security.keycloak;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.dto.auth.AuthTokenResponse;
import com.nextturn.enums.UserRole;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.exception.auth.AuthException;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class KeycloakTokenServiceTest {

    private static final String TOKEN_URL = "http://localhost:8180/realms/nextturn/protocol/openid-connect/token";
    private static final String ADMIN_USERS_URL = "http://localhost:8180/admin/realms/nextturn/users";
    private static final String ADMIN_CLIENTS_URL = "http://localhost:8180/admin/realms/nextturn/clients";

    private KeycloakTokenService tokenService;
    private ObjectMapper objectMapper;
    private KeycloakProperties properties;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        properties = new KeycloakProperties(
                "nextturn-backend",
                "secret-123",
                "nextturn",
                "http://localhost:8180",
                "http://localhost:8180/realms/nextturn",
                "http://localhost:8180/realms/nextturn/protocol/openid-connect/certs"
        );
        tokenService = new KeycloakTokenService(properties, objectMapper);
    }

    private String createRawJwt(Map<String, Object> payloadClaims) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payloadJson = objectMapper.writeValueAsString(payloadClaims);
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signature = Base64.getUrlEncoder().withoutPadding().encodeToString("mock-signature".getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + signature;
    }

    @Test
    @DisplayName("Should successfully parse and validate SUPERADMIN client role and route to /admin/dashboard")
    void shouldAllowSuperAdminClientRole() throws Exception {
        String token = createRawJwt(Map.of(
                "sub", "sa-uuid-1",
                "email", "sa@nextturn.com",
                "resource_access", Map.of(
                        "nextturn-backend", Map.of(
                                "roles", List.of("SUPERADMIN")
                        )
                )
        ));

        AuthTokenResponse response = tokenService.parseAndValidateAccessToken(token, "refresh-token-1", "id-token-1", 300L, 1800L, "Bearer");

        assertThat(response).isNotNull();
        assertThat(response.getPrimaryRole()).isEqualTo(UserRole.SUPERADMIN_VALUE);
        assertThat(response.getTargetDashboardUrl()).isEqualTo("/admin/dashboard");
        assertThat(response.getRoles()).contains("SUPERADMIN");
        assertThat(response.getEmail()).isEqualTo("sa@nextturn.com");
    }

    @Test
    @DisplayName("Should successfully parse and validate TENANT_ADMIN client role and route to /tenant/dashboard")
    void shouldAllowTenantAdminClientRole() throws Exception {
        String token = createRawJwt(Map.of(
                "sub", "admin-uuid-2",
                "email", "admin@clinic.vn",
                "tenant_code", "clinic_sai_gon",
                "resource_access", Map.of(
                        "nextturn-backend", Map.of(
                                "roles", List.of("TENANT_ADMIN")
                        )
                )
        ));

        AuthTokenResponse response = tokenService.parseAndValidateAccessToken(token, "refresh-token-2", null, 300L, 1800L, "Bearer");

        assertThat(response).isNotNull();
        assertThat(response.getPrimaryRole()).isEqualTo(UserRole.TENANT_ADMIN_VALUE);
        assertThat(response.getTargetDashboardUrl()).isEqualTo("/tenant/dashboard");
        assertThat(response.getTenantCode()).isEqualTo("clinic_sai_gon");
    }

    @Test
    @DisplayName("Should successfully parse and validate COUNTER_STAFF client role and route to /staff/counter")
    void shouldAllowCounterStaffClientRole() throws Exception {
        String token = createRawJwt(Map.of(
                "sub", "staff-uuid-3",
                "email", "staff@clinic.vn",
                "tenant_code", "clinic_sai_gon",
                "resource_access", Map.of(
                        "nextturn-backend", Map.of(
                                "roles", List.of("COUNTER_STAFF")
                        )
                )
        ));

        AuthTokenResponse response = tokenService.parseAndValidateAccessToken(token, "refresh-token-3", null, 300L, 1800L, "Bearer");

        assertThat(response).isNotNull();
        assertThat(response.getPrimaryRole()).isEqualTo(UserRole.COUNTER_STAFF_VALUE);
        assertThat(response.getTargetDashboardUrl()).isEqualTo("/staff/counter");
    }

    @Test
    @DisplayName("Should strictly reject END_USER client role with ROLE_NOT_PERMITTED exception")
    void shouldRejectEndUserRole() throws Exception {
        String token = createRawJwt(Map.of(
                "sub", "guest-uuid-4",
                "email", "guest@gmail.com",
                "resource_access", Map.of(
                        "nextturn-backend", Map.of(
                                "roles", List.of("END_USER")
                        )
                )
        ));

        assertThatThrownBy(() -> tokenService.parseAndValidateAccessToken(token, "refresh-4", null, 300L, 1800L, "Bearer"))
                .isInstanceOf(AuthException.class)
                .hasMessageContaining("End users (customers) are not permitted to log in via the management portal")
                .satisfies(ex -> {
                    AuthException authEx = (AuthException) ex;
                    assertThat(authEx.getCode()).isEqualTo(AuthErrorCode.ROLE_NOT_PERMITTED.code());
                });
    }

    @Test
    @DisplayName("Should successfully parse token with organization array claim matching Keycloak format")
    void shouldParseTokenWithOrganizationArray() throws Exception {
        String token = createRawJwt(Map.of(
                "sub", "d0c4911d-a83c-42e1-8463-9ba8fec1157f",
                "email", "admin@shop-b.com",
                "organization", List.of("shop-b"),
                "resource_access", Map.of(
                        "nextturn-backend", Map.of(
                                "roles", List.of("TENANT_ADMIN")
                        ),
                        "account", Map.of(
                                "roles", List.of("manage-account", "view-profile")
                        )
                )
        ));

        AuthTokenResponse response = tokenService.parseAndValidateAccessToken(token, "refresh-token-shop-b", null, 300L, 1800L, "Bearer");

        assertThat(response).isNotNull();
        assertThat(response.getUserId()).isEqualTo("d0c4911d-a83c-42e1-8463-9ba8fec1157f");
        assertThat(response.getEmail()).isEqualTo("admin@shop-b.com");
        assertThat(response.getTenantCode()).isEqualTo("shop-b");
        assertThat(response.getPrimaryRole()).isEqualTo(UserRole.TENANT_ADMIN_VALUE);
        assertThat(response.getTargetDashboardUrl()).isEqualTo("/tenant/dashboard");
    }

    @Test
    @DisplayName("Ticket 3C: suspending a user revokes their Dashboard SSE sessions even when Keycloak admin is mocked")
    void logoutUserInKeycloak_RevokesDashboardStreamSessionsInMockEnvironment() {
        // getServiceAccountToken() falls back to null here (no reachable Keycloak), i.e. the mock/offline path.
        DashboardStreamSessionService streamSessions = mock(DashboardStreamSessionService.class);
        tokenService.setStreamSessionService(streamSessions);

        tokenService.logoutUserInKeycloak("kc-user-123");

        verify(streamSessions).revokeAllForUser("kc-user-123");
    }

    @Test
    @DisplayName("Suspending a user revokes their Dashboard SSE sessions; reactivating does not")
    void updateUserStatusInKeycloak_RevokesSessionsOnlyWhenDisabling() {
        DashboardStreamSessionService streamSessions = mock(DashboardStreamSessionService.class);
        tokenService.setStreamSessionService(streamSessions);

        tokenService.updateUserStatusInKeycloak("kc-user-123", false);
        verify(streamSessions).revokeAllForUser("kc-user-123");

        tokenService.updateUserStatusInKeycloak("kc-user-456", true);
        verify(streamSessions, never()).revokeAllForUser("kc-user-456");
    }

    @Test
    @DisplayName("Deleting a staff user revokes their Dashboard SSE sessions even when Keycloak admin is mocked")
    void deleteStaffUserInKeycloak_RevokesDashboardStreamSessions() {
        DashboardStreamSessionService streamSessions = mock(DashboardStreamSessionService.class);
        tokenService.setStreamSessionService(streamSessions);

        tokenService.deleteStaffUserInKeycloak("org-1", "kc-user-123");

        verify(streamSessions).revokeAllForUser("kc-user-123");
    }

    @Test
    @DisplayName("Issue 2: syncCustomerIdentity provisions user with central_user_id attribute and assigns END_USER role")
    void syncCustomerIdentity_ProvisionsUserWithCentralUserIdAndEndUserRole() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KeycloakTokenService service = new KeycloakTokenService(properties, builder.build(), objectMapper);

        String searchByEmail = ADMIN_USERS_URL + "?email=customer@example.com&exact=true&briefRepresentation=false";
        String searchByUsername = ADMIN_USERS_URL + "?username=customer@example.com&exact=true&briefRepresentation=false";

        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("grant_type=client_credentials")))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByEmail))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByUsername))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer admin-token"))
                .andExpect(content().string(allOf(
                        containsString("\"central_user_id\":[\"central-user-1\"]"),
                        containsString("\"emailVerified\":true"),
                        containsString("\"requiredActions\":[]")
                )))
                .andRespond(withStatus(HttpStatus.CREATED)
                        .location(URI.create(ADMIN_USERS_URL + "/kc-123")));
        server.expect(requestTo(ADMIN_CLIENTS_URL + "?clientId=nextturn-backend"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[{\"id\":\"client-uuid\"}]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_CLIENTS_URL + "/client-uuid/roles/END_USER"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":\"role-uuid\",\"name\":\"END_USER\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-123/role-mappings/clients/client-uuid"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        String keycloakUserId = service.syncCustomerIdentity("Customer@Example.com", "Jane Doe", "central-user-1");

        assertThat(keycloakUserId).isEqualTo("kc-123");
        server.verify();
    }

    @Test
    @DisplayName("Issue 2: issueCustomerTokens uses password grant with reset-password and returns per-user END_USER JWT")
    void issueCustomerTokens_UsesPasswordGrantAndReturnsPerUserToken() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KeycloakTokenService service = new KeycloakTokenService(properties, builder.build(), objectMapper);

        String searchByEmail = ADMIN_USERS_URL + "?email=customer@example.com&exact=true&briefRepresentation=false";
        String userJson = objectMapper.writeValueAsString(Map.of(
                "id", "kc-123",
                "username", "customer@example.com",
                "email", "customer@example.com",
                "enabled", true,
                "emailVerified", true,
                "requiredActions", List.of()
        ));

        String userJwt = createRawJwt(Map.of(
                "sub", "kc-user-sub",
                "email", "customer@example.com",
                "central_user_id", "central-user-9",
                "resource_access", Map.of(
                        "nextturn-backend", Map.of("roles", List.of("END_USER"))
                )
        ));
        String tokenJson = objectMapper.writeValueAsString(Map.of(
                "access_token", userJwt,
                "refresh_token", "refresh-user-token",
                "expires_in", 300,
                "token_type", "Bearer"
        ));

        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("grant_type=client_credentials")))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByEmail))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[" + userJson + "]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-123/role-mappings"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer admin-token"))
                .andRespond(withSuccess(
                        "{\"clientMappings\":{\"nextturn-backend\":{\"mappings\":[{\"name\":\"END_USER\"}]}}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-123/reset-password"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(header("Authorization", "Bearer admin-token"))
                .andExpect(content().string(allOf(
                        containsString("\"type\":\"password\""),
                        containsString("\"temporary\":false")
                )))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(allOf(
                        containsString("grant_type=password"),
                        not(containsString("grant_type=client_credentials"))
                )))
                .andRespond(withSuccess(tokenJson, MediaType.APPLICATION_JSON));

        AuthTokenResponse response = service.issueCustomerTokens("customer@example.com", "central-user-9");

        assertThat(response.getAccessToken()).isEqualTo(userJwt);
        assertThat(response.getRefreshToken()).isEqualTo("refresh-user-token");
        assertThat(response.getUserId()).isEqualTo("central-user-9");
        assertThat(response.getEmail()).isEqualTo("customer@example.com");
        assertThat(response.getRoles()).contains("END_USER");
        server.verify();
    }

    @Test
    @DisplayName("Issue 2: issueCustomerTokens falls back to openid scope when realm rejects profile/email scopes")
    void issueCustomerTokens_FallsBackToOpenIdScopeOnInvalidScope() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KeycloakTokenService service = new KeycloakTokenService(properties, builder.build(), objectMapper);

        String searchByEmail = ADMIN_USERS_URL + "?email=customer@example.com&exact=true&briefRepresentation=false";
        String userJson = objectMapper.writeValueAsString(Map.of(
                "id", "kc-123",
                "username", "customer@example.com",
                "enabled", true
        ));
        String userJwt = createRawJwt(Map.of(
                "sub", "kc-user-sub",
                "central_user_id", "central-user-9",
                "resource_access", Map.of("nextturn-backend", Map.of("roles", List.of("END_USER")))
        ));

        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("grant_type=client_credentials")))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByEmail))
                .andRespond(withSuccess("[" + userJson + "]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-123/role-mappings"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer admin-token"))
                .andRespond(withSuccess(
                        "{\"clientMappings\":{\"nextturn-backend\":{\"mappings\":[{\"name\":\"END_USER\"}]}}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-123/reset-password"))
                .andExpect(method(HttpMethod.PUT))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("profile")))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"invalid_scope\",\"error_description\":\"Invalid scopes\"}"));
        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(allOf(
                        containsString("scope=openid"),
                        not(containsString("profile")),
                        not(containsString("email+"))
                )))
                .andRespond(withSuccess(objectMapper.writeValueAsString(Map.of(
                        "access_token", userJwt,
                        "refresh_token", "refresh-user-token",
                        "expires_in", 300,
                        "token_type", "Bearer"
                )), MediaType.APPLICATION_JSON));

        AuthTokenResponse response = service.issueCustomerTokens("customer@example.com", "central-user-9");

        assertThat(response.getUserId()).isEqualTo("central-user-9");
        assertThat(response.getRoles()).contains("END_USER");
        server.verify();
    }

    @Test
    @DisplayName("Should reject customer token when central_user_id claim does not match the authenticated customer")
    void parseAndValidateCustomerToken_RejectsMismatchedCentralUserId() throws Exception {
        String userJwt = createRawJwt(Map.of(
                "sub", "kc-user-sub",
                "email", "customer@example.com",
                "central_user_id", "central-user-other",
                "resource_access", Map.of("nextturn-backend", Map.of("roles", List.of("END_USER")))
        ));

        assertThatThrownBy(() -> tokenService.parseAndValidateCustomerToken(
                userJwt, "refresh-user-token", null, 300L, 2592000L, "Bearer",
                "central-user-9", "customer@example.com"))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getCode())
                        .isEqualTo(AuthErrorCode.KEYCLOAK_UNAVAILABLE.code()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUPERADMIN", "ROLE_SUPERADMIN", "TENANT_ADMIN", "COUNTER_STAFF"})
    @DisplayName("syncCustomerIdentity should reject privileged Keycloak accounts without updating user or assigning END_USER")
    void syncCustomerIdentity_RejectsPrivilegedAccountsWithoutMutation(String privilegedRole) throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KeycloakTokenService service = new KeycloakTokenService(properties, builder.build(), objectMapper);

        String email = "privileged@example.invalid";
        String searchByEmail = ADMIN_USERS_URL + "?email=" + email + "&exact=true&briefRepresentation=false";
        String userJson = objectMapper.writeValueAsString(Map.of(
                "id", "kc-priv-1",
                "username", email,
                "email", email,
                "enabled", true,
                "emailVerified", false,
                "requiredActions", List.of("UPDATE_PASSWORD")
        ));
        String roleMappingsJson = objectMapper.writeValueAsString(Map.of(
                "realmMappings", List.of(Map.of("name", privilegedRole))
        ));

        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByEmail))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[" + userJson + "]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-priv-1/role-mappings"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer admin-token"))
                .andRespond(withSuccess(roleMappingsJson, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> service.syncCustomerIdentity(email, "Privileged User", "central-priv-1"))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getCode())
                        .isEqualTo(AuthErrorCode.ROLE_NOT_PERMITTED.code()));

        // MockRestServiceServer verifies no unexpected PUT /users/{id} or POST /role-mappings calls occurred.
        server.verify();
    }

    @Test
    @DisplayName("syncCustomerIdentity should fail closed with KEYCLOAK_UNAVAILABLE when role-mappings lookup fails")
    void syncCustomerIdentity_FailsClosedWhenRoleMappingsLookupFails() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KeycloakTokenService service = new KeycloakTokenService(properties, builder.build(), objectMapper);

        String email = "user@example.invalid";
        String searchByEmail = ADMIN_USERS_URL + "?email=" + email + "&exact=true&briefRepresentation=false";
        String userJson = objectMapper.writeValueAsString(Map.of(
                "id", "kc-err-1",
                "username", email,
                "email", email,
                "enabled", true,
                "emailVerified", false,
                "requiredActions", List.of("UPDATE_PASSWORD")
        ));

        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByEmail))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[" + userJson + "]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-err-1/role-mappings"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThatThrownBy(() -> service.syncCustomerIdentity(email, "Some User", "central-err-1"))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getCode())
                        .isEqualTo(AuthErrorCode.KEYCLOAK_UNAVAILABLE.code()));

        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUPERADMIN", "ROLE_SUPERADMIN", "TENANT_ADMIN", "COUNTER_STAFF"})
    @DisplayName("issueCustomerTokens should reject privileged Keycloak accounts without calling reset-password")
    void issueCustomerTokens_RejectsPrivilegedAccountsWithoutPasswordReset(String privilegedRole) throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KeycloakTokenService service = new KeycloakTokenService(properties, builder.build(), objectMapper);

        String email = "staff@example.invalid";
        String searchByEmail = ADMIN_USERS_URL + "?email=" + email + "&exact=true&briefRepresentation=false";
        String userJson = objectMapper.writeValueAsString(Map.of(
                "id", "kc-priv-2",
                "username", email,
                "email", email,
                "enabled", true
        ));
        String roleMappingsJson = objectMapper.writeValueAsString(Map.of(
                "clientMappings", Map.of(
                        "nextturn-backend", Map.of(
                                "mappings", List.of(
                                        Map.of("name", "END_USER"),
                                        Map.of("name", privilegedRole)
                                )
                        )
                )
        ));

        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByEmail))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[" + userJson + "]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-priv-2/role-mappings"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer admin-token"))
                .andRespond(withSuccess(roleMappingsJson, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> service.issueCustomerTokens(email, "central-priv-2"))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getCode())
                        .isEqualTo(AuthErrorCode.ROLE_NOT_PERMITTED.code()));

        // MockRestServiceServer verifies PUT /reset-password and POST /token (password grant) were never called.
        server.verify();
    }

    @Test
    @DisplayName("issueCustomerTokens should fail closed with KEYCLOAK_UNAVAILABLE when role-mappings lookup fails")
    void issueCustomerTokens_FailsClosedWhenRoleMappingsLookupFails() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        KeycloakTokenService service = new KeycloakTokenService(properties, builder.build(), objectMapper);

        String email = "staff@example.invalid";
        String searchByEmail = ADMIN_USERS_URL + "?email=" + email + "&exact=true&briefRepresentation=false";
        String userJson = objectMapper.writeValueAsString(Map.of(
                "id", "kc-err-2",
                "username", email,
                "email", email,
                "enabled", true
        ));

        server.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(searchByEmail))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[" + userJson + "]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN_USERS_URL + "/kc-err-2/role-mappings"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> service.issueCustomerTokens(email, "central-err-2"))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getCode())
                        .isEqualTo(AuthErrorCode.KEYCLOAK_UNAVAILABLE.code()));

        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUPERADMIN", "ROLE_SUPERADMIN", "TENANT_ADMIN", "COUNTER_STAFF"})
    @DisplayName("parseAndValidateCustomerToken should reject tokens carrying any privileged role even when END_USER is present")
    void parseAndValidateCustomerToken_RejectsPrivilegedRoles(String privilegedRole) throws Exception {
        String userJwt = createRawJwt(Map.of(
                "sub", "kc-priv-sub",
                "email", "privileged@example.invalid",
                "central_user_id", "central-priv-3",
                "resource_access", Map.of(
                        "nextturn-backend", Map.of("roles", List.of("END_USER", privilegedRole))
                )
        ));

        assertThatThrownBy(() -> tokenService.parseAndValidateCustomerToken(
                userJwt, "refresh-priv-token", null, 300L, 2592000L, "Bearer",
                "central-priv-3", "privileged@example.invalid"))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getCode())
                        .isEqualTo(AuthErrorCode.ROLE_NOT_PERMITTED.code()));
    }
}
