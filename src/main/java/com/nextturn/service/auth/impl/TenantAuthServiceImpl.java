package com.nextturn.service.auth.impl;

import com.nextturn.dto.auth.AuthTokenResponse;
import com.nextturn.dto.auth.LogoutRequest;
import com.nextturn.dto.auth.RefreshTokenRequest;
import com.nextturn.dto.auth.TenantAuthRequest;
import com.nextturn.dto.auth.TenantAuthResponse;
import com.nextturn.dto.auth.TokenExchangeRequest;
import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.TenantStatus;
import com.nextturn.enums.UserRole;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.exception.auth.AuthException;
import com.nextturn.helper.KeycloakAuthHelper;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.keycloak.KeycloakTokenService;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.service.auth.TenantAuthService;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import com.nextturn.service.staff.TenantStaffService;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Service orchestrating REQ-AUTH-01: Tenant identification and staff login routing.
 * <p>
 * Validates the tenant code against {@code central__tenants} in the master schema,
 * checks active status, and uses {@link KeycloakAuthHelper} to generate the staff login URL.
 */
@Service
public class TenantAuthServiceImpl implements TenantAuthService {

    private static final Logger log = LoggerFactory.getLogger(TenantAuthServiceImpl.class);

    public static final List<String> STAFF_ALLOWED_ROLES = List.of(
            UserRole.TENANT_ADMIN_VALUE,
            UserRole.COUNTER_STAFF_VALUE
    );

    public static final List<String> MANAGEMENT_ALLOWED_ROLES = List.of(
            UserRole.SUPERADMIN_VALUE,
            UserRole.TENANT_ADMIN_VALUE,
            UserRole.COUNTER_STAFF_VALUE
    );

    private final CentralTenantRepository centralTenantRepository;
    private final KeycloakAuthHelper keycloakAuthHelper;
    private final KeycloakTokenService keycloakTokenService;
    private final TenantStaffService tenantStaffService;
    private DashboardStreamSessionService streamSessionService;

    @Autowired
    public TenantAuthServiceImpl(
            CentralTenantRepository centralTenantRepository,
            KeycloakAuthHelper keycloakAuthHelper,
            KeycloakTokenService keycloakTokenService,
            @Autowired(required = false) TenantStaffService tenantStaffService
    ) {
        this.centralTenantRepository = centralTenantRepository;
        this.keycloakAuthHelper = keycloakAuthHelper;
        this.keycloakTokenService = keycloakTokenService;
        this.tenantStaffService = tenantStaffService;
    }

    public TenantAuthServiceImpl(
            CentralTenantRepository centralTenantRepository,
            KeycloakAuthHelper keycloakAuthHelper,
            KeycloakTokenService keycloakTokenService
    ) {
        this(centralTenantRepository, keycloakAuthHelper, keycloakTokenService, null);
    }

    /**
     * Optional dashboard stream session registry so logout also evicts browser SSE connections.
     */
    @Autowired(required = false)
    public void setStreamSessionService(DashboardStreamSessionService streamSessionService) {
        this.streamSessionService = streamSessionService;
    }

    /**
     * Resolves and authenticates a tenant by their tenant code.
     *
     * @param request the tenant code request payload
     * @return {@link TenantAuthResponse} with tenant information and staff login redirect URL
     * @throws AuthException if tenant is not found (AUTH_003) or is inactive/blocked (AUTH_004)
     */
    @Transactional(readOnly = true)
    public TenantAuthResponse authenticateTenant(TenantAuthRequest request) {
        if (request == null || request.getTenantCode() == null || request.getTenantCode().isBlank()) {
            throw new AuthException(AuthErrorCode.TENANT_CODE_REQUIRED, "Tenant code must not be blank");
        }

        String cleanCode = request.getTenantCode().trim();
        LogContract.info(log, LogDomain.AUTH, "tenant_resolve")
                .outcome(LogOutcome.STARTED)
                .tenant(cleanCode)
                .emit();

        CentralTenant tenant = centralTenantRepository.findByTenantCodeIgnoreCaseAndIsDeletedFalse(cleanCode)
                .orElseThrow(() -> {
                    LogContract.warn(log, LogDomain.AUTH, "tenant_resolve")
                            .outcome(LogOutcome.REJECTED)
                            .tenant(cleanCode)
                            .reason("Tenant not found")
                            .emit();
                    return new AuthException(AuthErrorCode.TENANT_NOT_FOUND, "Tenant not found with code: " + cleanCode);
                });

        if (tenant.getStatus() != TenantStatus.ACTIVE) {
            LogContract.warn(log, LogDomain.AUTH, "tenant_resolve")
                    .outcome(LogOutcome.REJECTED)
                    .tenant(cleanCode)
                    .field("status", tenant.getStatus())
                    .emit();
            throw new AuthException(
                    AuthErrorCode.TENANT_INACTIVE,
                    "Tenant facility is not active. Current status: " + tenant.getStatus()
            );
        }

        String loginUrl = buildStaffLoginUrl(tenant);

        return TenantAuthResponse.builder()
                .tenantId(tenant.getId())
                .tenantCode(tenant.getTenantCode())
                .tenantName(tenant.getTenantName())
                .status(tenant.getStatus().name())
                .organisationId(tenant.getOrganisationId())
                .logoUrl(tenant.getLogoUrl())
                .loginUrl(loginUrl)
                .allowedRoles(STAFF_ALLOWED_ROLES)
                .build();
    }

    /**
     * Delegates staff login URL construction to {@link KeycloakAuthHelper}.
     *
     * @param tenant the authenticated tenant entity
     * @return absolute Keycloak OIDC authorization URL
     */
    public String buildStaffLoginUrl(CentralTenant tenant) {
        return keycloakAuthHelper.buildStaffLoginUrl(tenant);
    }

    /**
     * Resolves Super Admin login routing without tenant restriction.
     *
     * @return {@link TenantAuthResponse} pre-configured for Super Admin login
     */
    public TenantAuthResponse resolveSuperAdminLogin() {
        String loginUrl = keycloakAuthHelper.buildSuperAdminLoginUrl();
        return TenantAuthResponse.builder()
                .tenantId(null)
                .tenantCode(null)
                .tenantName("NextTurn Global Platform")
                .status("ACTIVE")
                .loginUrl(loginUrl)
                .allowedRoles(List.of(UserRole.SUPERADMIN_VALUE))
                .build();
    }

    /**
     * Exchanges OAuth2 authorization code with Keycloak, validates tenant status,
     * and strictly rejects END_USER roles.
     *
     * @param request code and optional redirectUri
     * @return {@link AuthTokenResponse} with tokens, verified roles, and routing targets
     */
    public AuthTokenResponse exchangeAuthorizationCode(TokenExchangeRequest request) {
        if (keycloakTokenService == null) {
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE, "Token service is not configured");
        }
        if (request == null || request.getCode() == null || request.getCode().isBlank()) {
            throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Authorization code must not be blank");
        }

        String redirectUri = (request.getRedirectUri() != null && !request.getRedirectUri().isBlank())
                ? request.getRedirectUri().trim()
                : keycloakAuthHelper.getDefaultRedirectUri();

        AuthTokenResponse response = keycloakTokenService.exchangeAuthorizationCode(request.getCode().trim(), redirectUri);
        validateTenantAffiliationIfPresent(response);

        if (tenantStaffService != null && response.getTenantCode() != null && !response.getTenantCode().isBlank()) {
            try {
                tenantStaffService.syncOrProvisionStaffOnLogin(
                        response.getTenantCode(),
                        response.getUserId(),
                        response.getEmail(),
                        response.getFullName(),
                        response.getRoles()
                );
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.AUTH, "staff_profile_login_sync")
                        .outcome(LogOutcome.DEGRADED)
                        .email(response.getEmail())
                        .cause(ex)
                        .emit();
            }
        }

        return response;
    }

    /**
     * Refreshes access tokens via Keycloak.
     *
     * @param request refresh token payload
     * @return {@link AuthTokenResponse} with fresh tokens
     */
    public AuthTokenResponse refreshAccessToken(RefreshTokenRequest request) {
        if (keycloakTokenService == null) {
            throw new AuthException(AuthErrorCode.KEYCLOAK_UNAVAILABLE, "Token service is not configured");
        }
        if (request == null || request.getRefreshToken() == null || request.getRefreshToken().isBlank()) {
            throw new AuthException(AuthErrorCode.INVALID_TOKEN, "Refresh token must not be blank");
        }

        AuthTokenResponse response = keycloakTokenService.refreshAccessToken(request.getRefreshToken().trim());
        validateTenantAffiliationIfPresent(response);
        return response;
    }

    private void validateTenantAffiliationIfPresent(AuthTokenResponse response) {
        if (response != null && response.getTenantCode() != null && !response.getTenantCode().isBlank()) {
            validateTenantCode(response.getTenantCode());
        }
    }

    private void validateTenantCode(String tenantCode) {
        CentralTenant tenant = centralTenantRepository.findByTenantCodeIgnoreCaseAndIsDeletedFalse(tenantCode)
                .orElseThrow(() -> new AuthException(AuthErrorCode.TENANT_NOT_FOUND, "Tenant facility not found: " + tenantCode));
        if (tenant.getStatus() != TenantStatus.ACTIVE) {
            throw new AuthException(AuthErrorCode.TENANT_INACTIVE, "Tenant facility is not active. Status: " + tenant.getStatus());
        }
    }

    /**
     * Logs out the user session, revokes refresh token in Keycloak, and clears Security and Tenant contexts.
     *
     * @param request    optional {@link LogoutRequest} containing the refresh token
     * @param authHeader optional Authorization header
     */
    public void logout(LogoutRequest request, String authHeader) {
        if (request != null && request.refreshToken() != null && !request.refreshToken().isBlank()) {
            if (keycloakTokenService != null) {
                keycloakTokenService.logout(request.refreshToken());
            }
        }
        revokeDashboardStreamSessions();
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
        LogContract.info(log, LogDomain.AUTH, "tenant_logout")
                .outcome(LogOutcome.SUCCESS)
                .emit();
    }

    /**
     * Tombstones every dashboard SSE session bound to the caller. Must run before the SecurityContext
     * is cleared, because the subject is only available from the current authentication.
     */
    private void revokeDashboardStreamSessions() {
        if (streamSessionService == null) {
            return;
        }
        String userId = SecurityContextHelper.resolveCurrentUser().map(AuthenticatedUser::userId).orElse(null);
        if (userId == null || userId.isBlank()) {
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
}
