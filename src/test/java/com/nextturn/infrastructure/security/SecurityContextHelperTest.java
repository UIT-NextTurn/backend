package com.nextturn.infrastructure.security;

import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityContextHelperTest {

    private SecurityContextHelper helper;

    @BeforeEach
    void setUp() {
        helper = new SecurityContextHelper();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Should return empty when SecurityContext is empty")
    void shouldReturnEmptyWhenNoAuth() {
        assertThat(helper.getCurrentUser()).isEmpty();
        assertThat(helper.getCurrentUserId()).isEmpty();
        assertThat(helper.getCurrentUserEmail()).isEmpty();
        assertThat(helper.getCurrentTenantId()).isEmpty();
        assertThat(helper.isAuthenticated()).isFalse();
    }

    @Test
    @DisplayName("Should return empty when user is anonymous")
    void shouldReturnEmptyForAnonymousUser() {
        AnonymousAuthenticationToken anon = new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")
        );
        SecurityContextHolder.getContext().setAuthentication(anon);

        assertThat(helper.getCurrentUser()).isEmpty();
        assertThat(helper.isAuthenticated()).isFalse();
    }

    @Test
    @DisplayName("Should extract tenantId from various claim formats")
    void shouldExtractTenantIdFromDifferentClaims() {
        // Test organization map claim
        Jwt jwtWithOrgMap = Jwt.withTokenValue("mock")
                .header("alg", "none")
                .subject("u-1")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .claim("email", "doc@clinic.com")
                .claim("organization", Map.of("id", "org-uuid-99", "name", "Downtown Clinic"))
                .build();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwtWithOrgMap, Collections.emptyList()));
        Optional<AuthenticatedUser> user1 = helper.getCurrentUser();
        assertThat(user1).isPresent();
        assertThat(user1.get().tenantId()).isEqualTo("org-uuid-99");
        assertThat(helper.getCurrentTenantId()).contains("org-uuid-99");

        // Test tenant_code claim
        Jwt jwtWithTenantCode = Jwt.withTokenValue("mock2")
                .header("alg", "none")
                .subject("u-2")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .claim("tenant_code", "hospital-north")
                .build();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwtWithTenantCode, Collections.emptyList()));
        Optional<AuthenticatedUser> user2 = helper.getCurrentUser();
        assertThat(user2).isPresent();
        assertThat(user2.get().tenantId()).isEqualTo("hospital-north");
    }

    @Test
    @DisplayName("Should prefer central_user_id claim over sub for customer JWTs")
    void shouldPreferCentralUserIdClaimOverSubject() {
        Jwt customerJwt = Jwt.withTokenValue("mock-customer")
                .header("alg", "none")
                .subject("kc-keycloak-user-uuid")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .claim("email", "customer@example.com")
                .claim("central_user_id", "central-user-uuid-123")
                .build();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(customerJwt, Collections.emptyList()));

        Optional<AuthenticatedUser> user = helper.getCurrentUser();
        assertThat(user).isPresent();
        assertThat(user.get().userId()).isEqualTo("central-user-uuid-123");
        assertThat(helper.getCurrentUserId()).contains("central-user-uuid-123");
    }

    @Test
    @DisplayName("Should fall back to sub when central_user_id claim is absent (staff JWTs)")
    void shouldFallBackToSubjectWhenCentralUserIdAbsent() {
        Jwt staffJwt = Jwt.withTokenValue("mock-staff")
                .header("alg", "none")
                .subject("staff-keycloak-uuid-456")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .claim("email", "staff@clinic.com")
                .build();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(staffJwt, Collections.emptyList()));

        Optional<AuthenticatedUser> user = helper.getCurrentUser();
        assertThat(user).isPresent();
        assertThat(user.get().userId()).isEqualTo("staff-keycloak-uuid-456");
    }

    @Test
    @DisplayName("Should fall back to sub when central_user_id claim is blank")
    void shouldFallBackToSubjectWhenCentralUserIdBlank() {
        Jwt customerJwt = Jwt.withTokenValue("mock-customer-blank")
                .header("alg", "none")
                .subject("kc-keycloak-user-uuid")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .claim("central_user_id", "   ")
                .build();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(customerJwt, Collections.emptyList()));

        assertThat(helper.getCurrentUserId()).contains("kc-keycloak-user-uuid");
    }

    @Test
    @DisplayName("Should fall back to sub when central_user_id claim is a non-string value")
    void shouldFallBackToSubjectWhenCentralUserIdNonString() {
        Jwt customerJwt = Jwt.withTokenValue("mock-customer-nonstring")
                .header("alg", "none")
                .subject("kc-keycloak-user-uuid")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .claim("central_user_id", List.of("central-user-1", "central-user-2"))
                .build();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(customerJwt, Collections.emptyList()));

        assertThat(helper.getCurrentUserId()).contains("kc-keycloak-user-uuid");
    }
}
