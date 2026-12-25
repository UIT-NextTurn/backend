package com.nextturn.service.auth;

import com.nextturn.dto.auth.ConfigureIdpRequest;
import com.nextturn.dto.auth.IdpDomainChallengeResponse;
import com.nextturn.dto.auth.TenantIdpResponse;
import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.IdpProviderType;
import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.exception.admin.AdminException;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.keycloak.IdpDiscoveryUrlValidator;
import com.nextturn.infrastructure.security.keycloak.IdpDomainVerificationService;
import com.nextturn.infrastructure.security.keycloak.KeycloakTokenService;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.service.auth.impl.TenantIdpServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.net.InetAddress;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TenantIdpServiceTest {

    private static final String TENANT_CODE = "clinic_sai_gon";
    private static final String ORG_ID = "org-uuid-12345";

    @Mock
    private CentralTenantRepository centralTenantRepository;

    @Mock
    private KeycloakTokenService keycloakTokenService;

    private TenantIdpServiceImpl idpService;
    private Map<String, List<String>> dnsTxtRecords;
    private CentralTenant mockTenant;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantCode(TENANT_CODE);
        dnsTxtRecords = new HashMap<>();
        IdpDiscoveryUrlValidator discoveryUrlValidator = new IdpDiscoveryUrlValidator(
                host -> new InetAddress[]{InetAddress.getByName("142.250.190.46")}
        );
        IdpDomainVerificationService domainVerificationService = new IdpDomainVerificationService(
                host -> dnsTxtRecords.getOrDefault(host, List.of())
        );
        idpService = new TenantIdpServiceImpl(
                centralTenantRepository,
                keycloakTokenService,
                discoveryUrlValidator,
                domainVerificationService,
                null
        );
        mockTenant = CentralTenant.builder()
                .id("tenant-id-1")
                .tenantCode(TENANT_CODE)
                .tenantName("Clinic Saigon")
                .organisationId(ORG_ID)
                .idpEmailDomain("clinic.vn")
                .idpDomainVerificationToken("nextturn-domain-verification=verified-token")
                .idpDomainVerifiedAt(LocalDateTime.now().minusMinutes(5))
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("Should successfully configure external IdP and link to Keycloak Organization when domain is verified")
    void shouldConfigureIdpSuccessfully() {
        ConfigureIdpRequest request = ConfigureIdpRequest.builder()
                .providerType(IdpProviderType.GOOGLE)
                .displayName("Clinic Google Workspace")
                .clientId("google-client-id")
                .clientSecret("google-client-secret")
                .emailDomain("clinic.vn")
                .build();

        TenantIdpResponse expectedResponse = TenantIdpResponse.builder()
                .alias("idp-" + TENANT_CODE)
                .providerId("google")
                .displayName("Clinic Google Workspace")
                .clientId("google-client-id")
                .emailDomains(List.of("clinic.vn"))
                .enabled(true)
                .build();

        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));
        when(centralTenantRepository.existsByIdpEmailDomainIgnoreCaseAndTenantCodeNotAndIsDeletedFalse("clinic.vn", TENANT_CODE))
                .thenReturn(false);
        when(keycloakTokenService.configureOrganizationIdp(eq(ORG_ID), eq(TENANT_CODE), any(ConfigureIdpRequest.class)))
                .thenReturn(expectedResponse);

        TenantIdpResponse actualResponse = idpService.configureIdp(request);

        assertThat(actualResponse).isNotNull();
        assertThat(actualResponse.getAlias()).isEqualTo("idp-clinic_sai_gon");
        assertThat(actualResponse.getProviderId()).isEqualTo("google");
        assertThat(actualResponse.getEmailDomains()).containsExactly("clinic.vn");
        assertThat(actualResponse.isEnabled()).isTrue();

        verify(keycloakTokenService).configureOrganizationIdp(ORG_ID, TENANT_CODE, request);
    }

    @Test
    @DisplayName("Should reject internal discoveryUrl with HTTP 400 and never call Keycloak")
    void shouldRejectInternalDiscoveryUrl() {
        ConfigureIdpRequest request = ConfigureIdpRequest.builder()
                .providerType(IdpProviderType.OIDC)
                .displayName("Malicious OIDC")
                .clientId("client-id")
                .clientSecret("client-secret")
                .discoveryUrl("http://nextturn-backend:8080/api/v1/health")
                .emailDomain("example-target-domain.invalid")
                .build();

        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));

        assertThatThrownBy(() -> idpService.configureIdp(request))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> {
                    AdminException adminEx = (AdminException) ex;
                    assertThat(adminEx.getCode()).isEqualTo(AdminErrorCode.IDP_DISCOVERY_URL_INVALID.code());
                    assertThat(adminEx.getHttpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                });

        verifyNoInteractions(keycloakTokenService);
    }

    @Test
    @DisplayName("Should reject unverified emailDomain with HTTP 400 and never call Keycloak")
    void shouldRejectUnverifiedEmailDomain() {
        mockTenant.setIdpEmailDomain(null);
        mockTenant.setIdpDomainVerifiedAt(null);

        ConfigureIdpRequest request = ConfigureIdpRequest.builder()
                .providerType(IdpProviderType.GOOGLE)
                .displayName("Clinic Google")
                .clientId("client-id")
                .clientSecret("client-secret")
                .emailDomain("clinic.vn")
                .build();

        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));
        when(centralTenantRepository.existsByIdpEmailDomainIgnoreCaseAndTenantCodeNotAndIsDeletedFalse("clinic.vn", TENANT_CODE))
                .thenReturn(false);

        assertThatThrownBy(() -> idpService.configureIdp(request))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> {
                    AdminException adminEx = (AdminException) ex;
                    assertThat(adminEx.getCode()).isEqualTo(AdminErrorCode.IDP_DOMAIN_NOT_VERIFIED.code());
                    assertThat(adminEx.getHttpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                });

        verifyNoInteractions(keycloakTokenService);
    }

    @Test
    @DisplayName("Should reject shared public email domain and platform domain with HTTP 400")
    void shouldRejectSharedAndPlatformDomains() {
        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));

        for (String disallowed : List.of("gmail.com", "outlook.com", "nextturn.com", "example-target-domain.invalid")) {
            ConfigureIdpRequest request = ConfigureIdpRequest.builder()
                    .providerType(IdpProviderType.GOOGLE)
                    .displayName("Clinic Google")
                    .clientId("client-id")
                    .clientSecret("client-secret")
                    .emailDomain(disallowed)
                    .build();

            assertThatThrownBy(() -> idpService.configureIdp(request))
                    .isInstanceOf(AdminException.class)
                    .satisfies(ex -> {
                        AdminException adminEx = (AdminException) ex;
                        assertThat(adminEx.getCode()).isEqualTo(AdminErrorCode.IDP_DOMAIN_INVALID.code());
                        assertThat(adminEx.getHttpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    });
        }

        verifyNoInteractions(keycloakTokenService);
    }

    @Test
    @DisplayName("Should reject email domain already claimed by another tenant with HTTP 409 Conflict")
    void shouldRejectAlreadyClaimedDomain() {
        ConfigureIdpRequest request = ConfigureIdpRequest.builder()
                .providerType(IdpProviderType.GOOGLE)
                .displayName("Clinic Google")
                .clientId("client-id")
                .clientSecret("client-secret")
                .emailDomain("other-clinic.vn")
                .build();

        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));
        when(centralTenantRepository.existsByIdpEmailDomainIgnoreCaseAndTenantCodeNotAndIsDeletedFalse("other-clinic.vn", TENANT_CODE))
                .thenReturn(true);

        assertThatThrownBy(() -> idpService.configureIdp(request))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> {
                    AdminException adminEx = (AdminException) ex;
                    assertThat(adminEx.getCode()).isEqualTo(AdminErrorCode.IDP_DOMAIN_ALREADY_CLAIMED.code());
                    assertThat(adminEx.getHttpStatus()).isEqualTo(HttpStatus.CONFLICT);
                });

        verifyNoInteractions(keycloakTokenService);
    }

    @Test
    @DisplayName("Should initiate DNS TXT challenge and verify domain ownership when TXT record matches")
    void shouldInitiateAndVerifyDomainOwnership() {
        mockTenant.setIdpEmailDomain(null);
        mockTenant.setIdpDomainVerificationToken(null);
        mockTenant.setIdpDomainVerifiedAt(null);

        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));
        when(centralTenantRepository.existsByIdpEmailDomainIgnoreCaseAndTenantCodeNotAndIsDeletedFalse("new-clinic.vn", TENANT_CODE))
                .thenReturn(false);
        when(centralTenantRepository.save(any(CentralTenant.class))).thenAnswer(inv -> inv.getArgument(0));

        IdpDomainChallengeResponse challenge = idpService.initiateDomainVerification("new-clinic.vn");
        assertThat(challenge.getEmailDomain()).isEqualTo("new-clinic.vn");
        assertThat(challenge.getTxtRecordHost()).isEqualTo("_nextturn-verification.new-clinic.vn");
        assertThat(challenge.getTxtRecordValue()).startsWith(IdpDomainVerificationService.TOKEN_PREFIX);
        assertThat(challenge.isVerified()).isFalse();

        // Missing TXT record fails with 400
        assertThatThrownBy(() -> idpService.verifyDomainOwnership("new-clinic.vn"))
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> assertThat(((AdminException) ex).getCode())
                        .isEqualTo(AdminErrorCode.IDP_DOMAIN_NOT_VERIFIED.code()));

        // Publishing TXT record succeeds
        dnsTxtRecords.put(challenge.getTxtRecordHost(), List.of(challenge.getTxtRecordValue()));

        IdpDomainChallengeResponse verified = idpService.verifyDomainOwnership("new-clinic.vn");
        assertThat(verified.isVerified()).isTrue();
        assertThat(verified.getVerifiedAt()).isNotNull();
        assertThat(mockTenant.getIdpDomainVerifiedAt()).isNotNull();
        verify(keycloakTokenService, never()).configureOrganizationIdp(any(), any(), any());
    }

    @Test
    @DisplayName("Should retrieve active external IdP configuration")
    void shouldGetActiveIdpConfig() {
        TenantIdpResponse expectedResponse = TenantIdpResponse.builder()
                .alias("idp-" + TENANT_CODE)
                .providerId("oidc")
                .displayName("Clinic SSO")
                .clientId("oidc-client-id")
                .emailDomains(List.of("clinic.vn"))
                .enabled(true)
                .build();

        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));
        when(keycloakTokenService.getOrganizationIdp(ORG_ID, TENANT_CODE)).thenReturn(expectedResponse);

        TenantIdpResponse actual = idpService.getIdpConfig();

        assertThat(actual).isNotNull();
        assertThat(actual.getProviderId()).isEqualTo("oidc");
    }

    @Test
    @DisplayName("Should throw IDP_NOT_FOUND when no IdP is configured for tenant")
    void shouldThrowWhenNoIdpConfigured() {
        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));
        when(keycloakTokenService.getOrganizationIdp(ORG_ID, TENANT_CODE)).thenReturn(null);

        assertThatThrownBy(() -> idpService.getIdpConfig())
                .isInstanceOf(AdminException.class)
                .satisfies(ex -> assertThat(((AdminException) ex).getCode()).isEqualTo(AdminErrorCode.IDP_NOT_FOUND.code()));
    }

    @Test
    @DisplayName("Should remove external IdP configuration from Keycloak")
    void shouldRemoveIdpSuccessfully() {
        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE)).thenReturn(Optional.of(mockTenant));

        idpService.removeIdp();

        verify(keycloakTokenService).removeOrganizationIdp(ORG_ID, TENANT_CODE);
    }

    @Test
    @DisplayName("Should throw TENANT_CONTEXT_MISSING when tenant code is not bound to request context")
    void shouldThrowWhenTenantContextMissing() {
        TenantContextHolder.clear();

        ConfigureIdpRequest request = ConfigureIdpRequest.builder()
                .providerType(IdpProviderType.OIDC)
                .displayName("SSO")
                .clientId("client")
                .clientSecret("secret")
                .emailDomain("clinic.vn")
                .build();

        assertThatThrownBy(() -> idpService.configureIdp(request))
                .isInstanceOf(TenantException.class)
                .satisfies(ex -> assertThat(((TenantException) ex).getCode()).isEqualTo(TenantErrorCode.TENANT_CONTEXT_MISSING.code()));
    }
}
