package com.nextturn.controller.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.entity.CentralTenant;
import com.nextturn.exception.GlobalExceptionHandler;
import com.nextturn.exception.admin.AdminErrorCode;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.keycloak.IdpDiscoveryUrlValidator;
import com.nextturn.infrastructure.security.keycloak.IdpDomainVerificationService;
import com.nextturn.infrastructure.security.keycloak.KeycloakProperties;
import com.nextturn.infrastructure.security.keycloak.KeycloakTokenService;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.service.auth.impl.TenantIdpServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end MockMvc + MockRestServiceServer regression test covering SSRF discoveryUrl rejection,
 * trustEmail=false, dedicated first-broker-login flow, and DNS TXT domain verification.
 */
class TenantIdpSecurityRegressionTest {

    private static final String TENANT_CODE = "clinic_sai_gon";
    private static final String ORG_ID = "org-uuid-regression";
    private static final String TOKEN_URL = "http://localhost:8180/realms/nextturn/protocol/openid-connect/token";

    private CentralTenantRepository centralTenantRepository;
    private MockRestServiceServer keycloakServer;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantCode(TENANT_CODE);
        centralTenantRepository = mock(CentralTenantRepository.class);

        KeycloakProperties properties = new KeycloakProperties(
                "nextturn-backend",
                "secret-123",
                "nextturn",
                "http://localhost:8180",
                "http://localhost:8180/realms/nextturn",
                "http://localhost:8180/realms/nextturn/protocol/openid-connect/certs"
        );
        RestClient.Builder restClientBuilder = RestClient.builder();
        keycloakServer = MockRestServiceServer.bindTo(restClientBuilder).build();

        IdpDiscoveryUrlValidator discoveryUrlValidator = new IdpDiscoveryUrlValidator(
                host -> new InetAddress[]{InetAddress.getByName("142.250.190.46")}
        );
        IdpDomainVerificationService domainVerificationService = new IdpDomainVerificationService(
                host -> List.of()
        );
        KeycloakTokenService keycloakTokenService = new KeycloakTokenService(
                properties,
                restClientBuilder,
                new ObjectMapper(),
                discoveryUrlValidator
        );
        TenantIdpServiceImpl idpService = new TenantIdpServiceImpl(
                centralTenantRepository,
                keycloakTokenService,
                discoveryUrlValidator,
                domainVerificationService,
                null
        );
        TenantIdpController controller = new TenantIdpController(idpService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("Negative regression: POST /api/v1/auth/idp with internal Docker discoveryUrl and .invalid domain returns HTTP 400 and makes zero Keycloak calls")
    void shouldRejectInternalDiscoveryUrlAndUnverifiedInvalidDomainWithZeroKeycloakCalls() throws Exception {
        CentralTenant tenant = CentralTenant.builder()
                .id("tenant-1")
                .tenantCode(TENANT_CODE)
                .tenantName("Clinic Saigon")
                .organisationId(ORG_ID)
                .build();
        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE))
                .thenReturn(Optional.of(tenant));

        String requestJson = """
                {
                    "providerType": "OIDC",
                    "displayName": "Internal Probe",
                    "clientId": "client-id",
                    "clientSecret": "client-secret",
                    "discoveryUrl": "http://nextturn-backend:8080/api/v1/health",
                    "emailDomain": "example-target-domain.invalid"
                }
                """;

        mockMvc.perform(post("/api/v1/auth/idp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(AdminErrorCode.IDP_DISCOVERY_URL_INVALID.code()));

        // Zero expectations registered on keycloakServer -> verifies zero calls to Keycloak Admin API
        keycloakServer.verify();
    }

    @Test
    @DisplayName("Positive path: verified domain and public HTTPS discoveryUrl returns HTTP 201 and sends trustEmail=false to Keycloak")
    void shouldProvisionVerifiedDomainWithTrustEmailFalse() throws Exception {
        CentralTenant tenant = CentralTenant.builder()
                .id("tenant-1")
                .tenantCode(TENANT_CODE)
                .tenantName("Clinic Saigon")
                .organisationId(ORG_ID)
                .idpEmailDomain("clinic-saigon.vn")
                .idpDomainVerificationToken("nextturn-domain-verification=token123")
                .idpDomainVerifiedAt(LocalDateTime.now().minusMinutes(2))
                .build();
        when(centralTenantRepository.findByTenantCodeAndIsDeletedFalse(TENANT_CODE))
                .thenReturn(Optional.of(tenant));
        when(centralTenantRepository.existsByIdpEmailDomainIgnoreCaseAndTenantCodeNotAndIsDeletedFalse("clinic-saigon.vn", TENANT_CODE))
                .thenReturn(false);

        keycloakServer.expect(requestTo(TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\"}", MediaType.APPLICATION_JSON));
        keycloakServer.expect(requestTo("http://localhost:8180/admin/realms/nextturn/identity-provider/instances"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.trustEmail").value(false))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.firstBrokerLoginFlowAlias")
                        .value(KeycloakTokenService.FIRST_BROKER_LOGIN_FLOW_ALIAS))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.config.discoveryUrl")
                        .value("https://accounts.google.com/.well-known/openid-configuration"))
                .andRespond(withStatus(HttpStatus.CREATED));
        keycloakServer.expect(requestTo("http://localhost:8180/admin/realms/nextturn/organizations/" + ORG_ID + "/identity-providers"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withNoContent());
        keycloakServer.expect(requestTo("http://localhost:8180/admin/realms/nextturn/organizations/" + ORG_ID + "/domains"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.name").value("clinic-saigon.vn"))
                .andRespond(withNoContent());

        String requestJson = """
                {
                    "providerType": "OIDC",
                    "displayName": "Clinic Saigon OIDC",
                    "clientId": "client-id",
                    "clientSecret": "client-secret",
                    "discoveryUrl": "https://accounts.google.com/.well-known/openid-configuration",
                    "emailDomain": "clinic-saigon.vn"
                }
                """;

        mockMvc.perform(post("/api/v1/auth/idp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.alias").value("idp-clinic_sai_gon"));

        keycloakServer.verify();
    }
}
