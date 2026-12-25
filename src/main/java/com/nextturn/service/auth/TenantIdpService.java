package com.nextturn.service.auth;

import com.nextturn.dto.auth.ConfigureIdpRequest;
import com.nextturn.dto.auth.IdpDomainChallengeResponse;
import com.nextturn.dto.auth.TenantIdpResponse;

/**
 * Service contract managing external Identity Provider (IdP) integration for enterprise Single Sign-On (SSO).
 * Connects the tenant's Keycloak Organization to external providers (Google, Microsoft Entra, OIDC, SAML)
 * and verifies domain routing.
 */
public interface TenantIdpService {

    /**
     * Generates and persists a DNS TXT ownership verification challenge for the tenant's corporate email domain.
     *
     * @param emailDomain corporate email domain to claim
     * @return DNS TXT challenge details and current verification status
     */
    IdpDomainChallengeResponse initiateDomainVerification(String emailDomain);

    /**
     * Verifies DNS TXT ownership for the tenant's claimed corporate email domain.
     *
     * @param emailDomain corporate email domain to verify
     * @return verified domain status
     */
    IdpDomainChallengeResponse verifyDomainOwnership(String emailDomain);

    /**
     * Configures and associates an external Identity Provider with the tenant's Keycloak Organization.
     * Also registers the tenant's corporate email domain for automatic SSO redirection.
     *
     * @param request provider configuration payload
     * @return active {@link TenantIdpResponse}
     */
    TenantIdpResponse configureIdp(ConfigureIdpRequest request);

    /**
     * Retrieves current external Identity Provider configuration for the caller's tenant.
     *
     * @return active {@link TenantIdpResponse}
     */
    TenantIdpResponse getIdpConfig();

    /**
     * Removes external Identity Provider link and deletes the IdP instance from Keycloak.
     */
    void removeIdp();
}
