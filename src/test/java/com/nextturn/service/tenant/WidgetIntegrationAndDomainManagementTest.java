package com.nextturn.service.tenant;

import com.nextturn.dto.auth.AuthTokenResponse;
import com.nextturn.dto.auth.CustomerWidgetSsoRequest;
import com.nextturn.dto.tenant.AddWidgetAllowedDomainRequest;
import com.nextturn.dto.tenant.PublicWidgetConfigResponse;
import com.nextturn.dto.tenant.RotateWidgetSecretResponse;
import com.nextturn.dto.tenant.TenantWidgetConfigResponse;
import com.nextturn.entity.CentralAllowedDomain;
import com.nextturn.entity.CentralTenant;
import com.nextturn.entity.CentralUser;
import com.nextturn.enums.TenantStatus;
import com.nextturn.enums.UserRole;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.exception.auth.AuthException;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.infrastructure.security.keycloak.KeycloakTokenService;
import com.nextturn.repository.auth.CentralAllowedDomainRepository;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.repository.auth.CentralUserRepository;
import com.nextturn.service.auth.OtpService;
import com.nextturn.service.auth.impl.CustomerAuthServiceImpl;
import com.nextturn.service.tenant.impl.TenantWidgetConfigServiceImpl;
import com.nextturn.util.WidgetOriginUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying:
 * 1. Strict full-origin whitelist matching (fixing scheme-truncation bug on https:// entries).
 * 2. 8-field Business HMAC verification with single-use nonce replay protection (AUTH_024).
 * 3. Public non-secret widget config endpoint projection and allowed-domain CRUD + secret rotation.
 */
@ExtendWith(MockitoExtension.class)
class WidgetIntegrationAndDomainManagementTest {

    @Mock
    private CentralTenantRepository centralTenantRepository;
    @Mock
    private CentralAllowedDomainRepository allowedDomainRepository;
    @Mock
    private CentralUserRepository centralUserRepository;
    @Mock
    private OtpService otpService;
    @Mock
    private KeycloakTokenService keycloakTokenService;
    @Mock
    private TenantCacheService tenantCacheService;

    private TenantWidgetConfigServiceImpl widgetConfigService;
    private CustomerAuthServiceImpl customerAuthService;

    private CentralTenant activeTenant;

    @BeforeEach
    void setUp() {
        widgetConfigService = new TenantWidgetConfigServiceImpl(
                centralTenantRepository,
                allowedDomainRepository,
                tenantCacheService,
                null
        );
        customerAuthService = new CustomerAuthServiceImpl(
                centralUserRepository,
                otpService,
                keycloakTokenService,
                centralTenantRepository,
                allowedDomainRepository,
                null
        );

        activeTenant = CentralTenant.builder()
                .id("t-001")
                .tenantCode("bv-tam-duc")
                .tenantName("Bệnh viện Tâm Đức")
                .status(TenantStatus.ACTIVE)
                .isDeleted(false)
                .widgetApiKey("nt_pub_tamduc001")
                .widgetSecretKey("nt_sec_tamduc_super_secret_001")
                .build();
    }

    @Test
    @DisplayName("WidgetOriginUtil matches full https:// and http://localhost[:port] origins accurately without truncating scheme")
    void fullOriginMatching_WorksAccuratelyAndRejectsMismatches() {
        List<CentralAllowedDomain> allowed = List.of(
                CentralAllowedDomain.builder().id("d-1").tenantId("t-001").domainName("https://clinic-saigon.vn").build(),
                CentralAllowedDomain.builder().id("d-2").tenantId("t-001").domainName("https://app.clinic.vn:8443").build(),
                CentralAllowedDomain.builder().id("d-3").tenantId("t-001").domainName("http://localhost:5173").build()
        );

        assertThat(WidgetOriginUtil.isDomainWhitelisted("https://clinic-saigon.vn", allowed)).isTrue();
        assertThat(WidgetOriginUtil.isDomainWhitelisted("https://clinic-saigon.vn:443", allowed)).isTrue();
        assertThat(WidgetOriginUtil.isDomainWhitelisted("https://clinic-saigon.vn/booking", allowed)).isTrue();
        assertThat(WidgetOriginUtil.isDomainWhitelisted("https://app.clinic.vn:8443", allowed)).isTrue();
        assertThat(WidgetOriginUtil.isDomainWhitelisted("http://localhost:5173", allowed)).isTrue();

        // Scheme, port, and subdomain mismatches must be rejected
        assertThat(WidgetOriginUtil.isDomainWhitelisted("http://clinic-saigon.vn", allowed)).isFalse();
        assertThat(WidgetOriginUtil.isDomainWhitelisted("https://app.clinic.vn", allowed)).isFalse();
        assertThat(WidgetOriginUtil.isDomainWhitelisted("https://evil.clinic-saigon.vn", allowed)).isFalse();
        assertThat(WidgetOriginUtil.isDomainWhitelisted("http://localhost:3000", allowed)).isFalse();
    }

    @Test
    @DisplayName("Widget SSO 8-field HMAC succeeds once with valid nonce and rejects replay with AUTH_024")
    void authenticateWidgetSso_EightFieldWithNonce_SucceedsOnceAndRejectsReplay() {
        long nowSec = Instant.now().getEpochSecond();
        String origin = "https://clinic-saigon.vn";
        String nonce = "nonce_value_1234567890abcdef";

        when(centralTenantRepository.findByWidgetApiKeyAndIsDeletedFalse("nt_pub_tamduc001"))
                .thenReturn(Optional.of(activeTenant));
        when(allowedDomainRepository.findByTenantId("t-001")).thenReturn(List.of(
                CentralAllowedDomain.builder().id("d-1").tenantId("t-001").domainName(origin).build()
        ));
        when(centralUserRepository.findByEmailIgnoreCaseAndIsDeletedFalse("guest@clinic-saigon.vn"))
                .thenReturn(Optional.empty());
        when(centralUserRepository.save(any(CentralUser.class))).thenAnswer(inv -> inv.getArgument(0));
        when(keycloakTokenService.issueCustomerTokens(eq("guest@clinic-saigon.vn"), any()))
                .thenReturn(AuthTokenResponse.builder()
                        .accessToken("jwt-real-token")
                        .refreshToken("jwt-real-refresh")
                        .userId("usr-1")
                        .email("guest@clinic-saigon.vn")
                        .primaryRole(UserRole.END_USER_VALUE)
                        .build());

        String canonical8 = CustomerAuthServiceImpl.buildCanonicalWidgetPayloadV2(
                "nt_pub_tamduc001",
                "MEM-42",
                "guest@clinic-saigon.vn",
                "0901234567",
                "Nguyễn Văn A",
                nowSec,
                origin,
                nonce
        );
        String sig = CustomerAuthServiceImpl.computeHmacSha256Hex(canonical8, activeTenant.getWidgetSecretKey());

        CustomerWidgetSsoRequest request = CustomerWidgetSsoRequest.builder()
                .widgetApiKey("nt_pub_tamduc001")
                .externalMemberId("MEM-42")
                .email("guest@clinic-saigon.vn")
                .phoneNumber("0901234567")
                .fullName("Nguyễn Văn A")
                .timestamp(nowSec)
                .originDomain(origin)
                .nonce(nonce)
                .signature(sig)
                .build();

        AuthTokenResponse first = customerAuthService.authenticateWidgetSso(request, null, origin, null);
        assertThat(first.getAccessToken()).isEqualTo("jwt-real-token");

        // Second submission with the exact same nonce must fail with 409 AUTH_024
        assertThatThrownBy(() -> customerAuthService.authenticateWidgetSso(request, null, origin, null))
                .isInstanceOf(AuthException.class)
                .extracting("code")
                .isEqualTo(AuthErrorCode.WIDGET_NONCE_REPLAYED.code());
    }

    @Test
    @DisplayName("getPublicWidgetConfig projects normalized CSP origins and never exposes widgetSecretKey")
    void getPublicWidgetConfig_ReturnsNormalizedOriginsAndConfiguredFlag() {
        when(centralTenantRepository.findByTenantCodeIgnoreCaseAndIsDeletedFalse("bv-tam-duc"))
                .thenReturn(Optional.of(activeTenant));
        when(allowedDomainRepository.findByTenantIdOrderByCreatedAtAsc("t-001")).thenReturn(List.of(
                CentralAllowedDomain.builder().id("d-1").tenantId("t-001").domainName("https://clinic-saigon.vn").build(),
                CentralAllowedDomain.builder().id("d-2").tenantId("t-001").domainName("localhost:3000").build(),
                CentralAllowedDomain.builder().id("d-3").tenantId("t-001").domainName("booking.tamduc.vn").build()
        ));

        PublicWidgetConfigResponse config = widgetConfigService.getPublicWidgetConfig("bv-tam-duc");

        assertThat(config.isConfigured()).isTrue();
        assertThat(config.isHasSecret()).isTrue();
        assertThat(config.getWidgetApiKey()).isEqualTo("nt_pub_tamduc001");
        assertThat(config.getAllowedOrigins()).containsExactly(
                "https://clinic-saigon.vn",
                "http://localhost:3000",
                "https://booking.tamduc.vn"
        );
    }

    @Test
    @DisplayName("addAllowedDomain normalizes origin, rejects invalid http:// or wildcard, and rejects duplicates")
    void addAllowedDomain_ValidatesAndPersistsNormalizedOrigin() {
        when(centralTenantRepository.findById("bv-tam-duc")).thenReturn(Optional.empty());
        when(centralTenantRepository.findByTenantCodeIgnoreCaseAndIsDeletedFalse("bv-tam-duc"))
                .thenReturn(Optional.of(activeTenant));
        when(allowedDomainRepository.findByTenantIdOrderByCreatedAtAsc("t-001"))
                .thenReturn(List.of())
                .thenReturn(List.of(CentralAllowedDomain.builder()
                        .id("d-new")
                        .tenantId("t-001")
                        .domainName("https://partner.vn")
                        .build()));

        TenantWidgetConfigResponse response = widgetConfigService.addAllowedDomain(
                "bv-tam-duc",
                AddWidgetAllowedDomainRequest.builder().domainName("HTTPS://Partner.VN/").build()
        );

        ArgumentCaptor<CentralAllowedDomain> captor = ArgumentCaptor.forClass(CentralAllowedDomain.class);
        verify(allowedDomainRepository).save(captor.capture());
        assertThat(captor.getValue().getDomainName()).isEqualTo("https://partner.vn");
        assertThat(response.getAllowedOrigins()).containsExactly("https://partner.vn");

        // Reject plain HTTP for non-localhost and wildcards
        assertThatThrownBy(() -> widgetConfigService.addAllowedDomain(
                "bv-tam-duc",
                AddWidgetAllowedDomainRequest.builder().domainName("http://partner.vn").build()
        ))
                .isInstanceOf(TenantException.class)
                .extracting("code")
                .isEqualTo(TenantErrorCode.INVALID_WIDGET_ORIGIN.code());

        assertThatThrownBy(() -> widgetConfigService.addAllowedDomain(
                "bv-tam-duc",
                AddWidgetAllowedDomainRequest.builder().domainName("https://*.partner.vn").build()
        ))
                .isInstanceOf(TenantException.class)
                .extracting("code")
                .isEqualTo(TenantErrorCode.INVALID_WIDGET_ORIGIN.code());

        // Reject duplicate origin
        assertThatThrownBy(() -> widgetConfigService.addAllowedDomain(
                "bv-tam-duc",
                AddWidgetAllowedDomainRequest.builder().domainName("https://partner.vn").build()
        ))
                .isInstanceOf(TenantException.class)
                .extracting("code")
                .isEqualTo(TenantErrorCode.WIDGET_DOMAIN_ALREADY_EXISTS.code());
    }

    @Test
    @DisplayName("rotateWidgetSecret generates new nt_sec_ secret and evicts tenant cache")
    void rotateWidgetSecret_GeneratesFreshSecretAndEvictsCache() {
        when(centralTenantRepository.findById("t-001")).thenReturn(Optional.of(activeTenant));
        when(centralTenantRepository.save(any(CentralTenant.class))).thenAnswer(inv -> inv.getArgument(0));

        String oldSecret = activeTenant.getWidgetSecretKey();
        RotateWidgetSecretResponse rotated = widgetConfigService.rotateWidgetSecret("t-001");

        assertThat(rotated.getWidgetApiKey()).isEqualTo("nt_pub_tamduc001");
        assertThat(rotated.getWidgetSecretKey()).startsWith("nt_sec_").isNotEqualTo(oldSecret);
        verify(tenantCacheService).evictTenantConfigCache("t-001", "bv-tam-duc");
    }
}
