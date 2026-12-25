package com.nextturn.service.auth.impl;

import com.nextturn.dto.auth.ConfigureIdpRequest;
import com.nextturn.dto.auth.IdpDomainChallengeResponse;
import com.nextturn.dto.auth.TenantIdpResponse;
import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.IdpProviderType;
import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.exception.admin.AdminException;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.infrastructure.security.keycloak.IdpDiscoveryUrlValidator;
import com.nextturn.infrastructure.security.keycloak.IdpDomainVerificationService;
import com.nextturn.infrastructure.security.keycloak.KeycloakTokenService;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.service.BaseService;
import com.nextturn.service.auth.TenantIdpService;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * Default implementation of {@link TenantIdpService} managing external Identity Provider (IdP) integration
 * for enterprise Single Sign-On (SSO).
 */
@Service
public class TenantIdpServiceImpl extends BaseService implements TenantIdpService {

    private static final Logger log = LoggerFactory.getLogger(TenantIdpServiceImpl.class);

    private final CentralTenantRepository centralTenantRepository;
    private final KeycloakTokenService keycloakTokenService;
    private final IdpDiscoveryUrlValidator discoveryUrlValidator;
    private final IdpDomainVerificationService domainVerificationService;

    @Autowired
    public TenantIdpServiceImpl(
            CentralTenantRepository centralTenantRepository,
            KeycloakTokenService keycloakTokenService,
            @Autowired(required = false) IdpDiscoveryUrlValidator discoveryUrlValidator,
            @Autowired(required = false) IdpDomainVerificationService domainVerificationService,
            @Autowired(required = false) TransactionTemplate transactionTemplate
    ) {
        super(transactionTemplate);
        this.centralTenantRepository = centralTenantRepository;
        this.keycloakTokenService = keycloakTokenService;
        this.discoveryUrlValidator = discoveryUrlValidator != null ? discoveryUrlValidator : new IdpDiscoveryUrlValidator();
        this.domainVerificationService = domainVerificationService != null ? domainVerificationService : new IdpDomainVerificationService();
    }

    public TenantIdpServiceImpl(
            CentralTenantRepository centralTenantRepository,
            KeycloakTokenService keycloakTokenService,
            TransactionTemplate transactionTemplate
    ) {
        this(centralTenantRepository, keycloakTokenService, new IdpDiscoveryUrlValidator(), new IdpDomainVerificationService(), transactionTemplate);
    }

    public TenantIdpServiceImpl(
            CentralTenantRepository centralTenantRepository,
            KeycloakTokenService keycloakTokenService
    ) {
        this(centralTenantRepository, keycloakTokenService, new IdpDiscoveryUrlValidator(), new IdpDomainVerificationService(), null);
    }

    @Override
    public IdpDomainChallengeResponse initiateDomainVerification(String emailDomain) {
        String tenantCode = resolveCurrentTenantCode();
        CentralTenant tenant = resolveCentralTenant(tenantCode);

        String normalizedDomain = domainVerificationService.normalizeAndValidateDomain(emailDomain);
        ensureDomainAvailableGlobally(normalizedDomain, tenantCode);

        if (normalizedDomain.equalsIgnoreCase(tenant.getIdpEmailDomain())
                && tenant.getIdpDomainVerifiedAt() != null
                && tenant.getIdpDomainVerificationToken() != null) {
            return IdpDomainChallengeResponse.builder()
                    .emailDomain(normalizedDomain)
                    .txtRecordHost(domainVerificationService.buildTxtRecordHost(normalizedDomain))
                    .txtRecordValue(tenant.getIdpDomainVerificationToken())
                    .verified(true)
                    .verifiedAt(tenant.getIdpDomainVerifiedAt())
                    .build();
        }

        String token = domainVerificationService.generateVerificationToken();
        executeInTransaction(status -> {
            tenant.setIdpEmailDomain(normalizedDomain);
            tenant.setIdpDomainVerificationToken(token);
            tenant.setIdpDomainVerifiedAt(null);
            return centralTenantRepository.save(tenant);
        });

        LogContract.info(log, LogDomain.AUTH, "idp_domain_challenge_created")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .field("emailDomain", normalizedDomain)
                .emit();

        return IdpDomainChallengeResponse.builder()
                .emailDomain(normalizedDomain)
                .txtRecordHost(domainVerificationService.buildTxtRecordHost(normalizedDomain))
                .txtRecordValue(token)
                .verified(false)
                .verifiedAt(null)
                .build();
    }

    @Override
    public IdpDomainChallengeResponse verifyDomainOwnership(String emailDomain) {
        String tenantCode = resolveCurrentTenantCode();
        CentralTenant tenant = resolveCentralTenant(tenantCode);

        String normalizedDomain = domainVerificationService.normalizeAndValidateDomain(emailDomain);
        ensureDomainAvailableGlobally(normalizedDomain, tenantCode);

        if (!normalizedDomain.equalsIgnoreCase(tenant.getIdpEmailDomain())
                || tenant.getIdpDomainVerificationToken() == null
                || tenant.getIdpDomainVerificationToken().isBlank()) {
            throw new AdminException(
                    AdminErrorCode.IDP_DOMAIN_NOT_VERIFIED,
                    "No active DNS TXT verification challenge exists for domain [" + normalizedDomain + "]. Request a challenge first."
            );
        }

        boolean verified = domainVerificationService.verifyDnsTxtOwnership(
                normalizedDomain,
                tenant.getIdpDomainVerificationToken()
        );
        if (!verified) {
            throw new AdminException(
                    AdminErrorCode.IDP_DOMAIN_NOT_VERIFIED,
                    "DNS TXT verification record for domain [" + normalizedDomain + "] was not found. Publish the challenge token at ["
                            + domainVerificationService.buildTxtRecordHost(normalizedDomain) + "] and retry."
            );
        }

        LocalDateTime verifiedAt = LocalDateTime.now();
        executeInTransaction(status -> {
            tenant.setIdpDomainVerifiedAt(verifiedAt);
            return centralTenantRepository.save(tenant);
        });

        LogContract.info(log, LogDomain.AUTH, "idp_domain_verified")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .field("emailDomain", normalizedDomain)
                .emit();

        return IdpDomainChallengeResponse.builder()
                .emailDomain(normalizedDomain)
                .txtRecordHost(domainVerificationService.buildTxtRecordHost(normalizedDomain))
                .txtRecordValue(tenant.getIdpDomainVerificationToken())
                .verified(true)
                .verifiedAt(verifiedAt)
                .build();
    }

    @Override
    public TenantIdpResponse configureIdp(ConfigureIdpRequest request) {
        String tenantCode = resolveCurrentTenantCode();
        CentralTenant tenant = resolveCentralTenant(tenantCode);

        validateDiscoveryUrl(request);

        String normalizedDomain = domainVerificationService.normalizeAndValidateDomain(request.getEmailDomain());
        ensureDomainAvailableGlobally(normalizedDomain, tenantCode);
        ensureDomainVerifiedForTenant(tenant, normalizedDomain);
        request.setEmailDomain(normalizedDomain);

        String orgId = tenant.getOrganisationId();
        if (orgId == null || orgId.isBlank()) {
            orgId = keycloakTokenService.ensureOrganizationExists(tenantCode, tenant.getTenantName());
            final String finalOrgId = orgId;
            executeInTransaction(status -> {
                tenant.setOrganisationId(finalOrgId);
                return centralTenantRepository.save(tenant);
            });
        }

        LogContract.info(log, LogDomain.AUTH, "idp_configured")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .entity("org", orgId)
                .field("providerType", request.getProviderType())
                .emit();

        return keycloakTokenService.configureOrganizationIdp(orgId, tenantCode, request);
    }

    private void validateDiscoveryUrl(ConfigureIdpRequest request) {
        boolean requiresDiscovery = request.getProviderType() == IdpProviderType.OIDC
                || request.getProviderType() == IdpProviderType.MICROSOFT_ENTRA;
        if (requiresDiscovery) {
            String validated = discoveryUrlValidator.validate(request.getDiscoveryUrl());
            request.setDiscoveryUrl(validated);
        } else {
            String validated = discoveryUrlValidator.validateIfPresent(request.getDiscoveryUrl());
            if (validated != null) {
                request.setDiscoveryUrl(validated);
            }
        }
    }

    private void ensureDomainAvailableGlobally(String normalizedDomain, String tenantCode) {
        if (centralTenantRepository.existsByIdpEmailDomainIgnoreCaseAndTenantCodeNotAndIsDeletedFalse(normalizedDomain, tenantCode)) {
            throw new AdminException(
                    AdminErrorCode.IDP_DOMAIN_ALREADY_CLAIMED,
                    "Email domain [" + normalizedDomain + "] is already claimed by another tenant"
            );
        }
    }

    private void ensureDomainVerifiedForTenant(CentralTenant tenant, String normalizedDomain) {
        if (!normalizedDomain.equalsIgnoreCase(tenant.getIdpEmailDomain()) || tenant.getIdpDomainVerifiedAt() == null) {
            throw new AdminException(
                    AdminErrorCode.IDP_DOMAIN_NOT_VERIFIED,
                    "Email domain [" + normalizedDomain + "] has not completed DNS TXT ownership verification for this tenant"
            );
        }
    }

    @Override
    @Transactional(readOnly = true)
    public TenantIdpResponse getIdpConfig() {
        String tenantCode = resolveCurrentTenantCode();
        CentralTenant tenant = resolveCentralTenant(tenantCode);

        TenantIdpResponse response = keycloakTokenService.getOrganizationIdp(tenant.getOrganisationId(), tenantCode);
        if (response == null) {
            throw new AdminException(AdminErrorCode.IDP_NOT_FOUND, "No external Identity Provider is currently configured for this tenant");
        }
        return response;
    }

    @Override
    public void removeIdp() {
        String tenantCode = resolveCurrentTenantCode();
        CentralTenant tenant = resolveCentralTenant(tenantCode);

        keycloakTokenService.removeOrganizationIdp(tenant.getOrganisationId(), tenantCode);
        LogContract.info(log, LogDomain.AUTH, "idp_removed")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .emit();
    }

    private CentralTenant resolveCentralTenant(String tenantCode) {
        return centralTenantRepository.findByTenantCodeAndIsDeletedFalse(tenantCode)
                .orElseThrow(() -> new TenantException(TenantErrorCode.TENANT_NOT_FOUND, "Tenant [" + tenantCode + "] not found in registry"));
    }
}

