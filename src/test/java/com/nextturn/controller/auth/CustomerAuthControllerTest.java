package com.nextturn.controller.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.config.CorsConfig;
import com.nextturn.config.RestClientConfig;
import com.nextturn.config.ScalarConfig;
import com.nextturn.dto.auth.AuthTokenResponse;
import com.nextturn.dto.auth.CustomerOtpResponse;
import com.nextturn.dto.auth.CustomerSendOtpRequest;
import com.nextturn.dto.auth.CustomerVerifyOtpRequest;
import com.nextturn.dto.auth.CustomerWidgetSsoRequest;
import com.nextturn.entity.CentralAllowedDomain;
import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.TenantStatus;
import com.nextturn.enums.UserRole;
import com.nextturn.exception.GlobalExceptionHandler;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.exception.auth.AuthException;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.security.TestSecurityConfig;
import com.nextturn.infrastructure.security.config.SecurityConfig;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtGrantedAuthoritiesConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakTokenService;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.repository.auth.CentralAllowedDomainRepository;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.repository.auth.CentralUserRepository;
import com.nextturn.service.auth.CustomerAuthService;
import com.nextturn.service.auth.OtpService;
import com.nextturn.service.auth.impl.CustomerAuthServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(CustomerAuthController.class)
@EnableMethodSecurity(prePostEnabled = true)
@Import({
        ScalarConfig.class,
        RestClientConfig.class,
        SecurityConfig.class,
        TestSecurityConfig.class,
        CorsConfig.class,
        TenantContextFilter.class,
        KeycloakJwtAuthenticationConverter.class,
        KeycloakJwtGrantedAuthoritiesConverter.class,
        CurrentUserArgumentResolver.class,
        SecurityContextHelper.class,
        GlobalExceptionHandler.class
})
class CustomerAuthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @MockitoBean
    private CustomerAuthService customerAuthService;

    @Test
    @DisplayName("POST /api/v1/auth/customer/otp/send - Should return 200 and dispatch OTP")
    void shouldSendOtpSuccessfully() throws Exception {
        CustomerOtpResponse mockResponse = CustomerOtpResponse.builder()
                .email("patient@example.com")
                .expiresInSeconds(300)
                .message("Verification code has been dispatched")
                .existingUser(true)
                .build();

        when(customerAuthService.sendOtp(any(), any(), any(), any())).thenReturn(mockResponse);

        CustomerSendOtpRequest request = CustomerSendOtpRequest.builder()
                .email("patient@example.com")
                .build();

        mockMvc.perform(post("/api/v1/auth/customer/otp/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.email").value("patient@example.com"))
                .andExpect(jsonPath("$.data.expiresInSeconds").value(300))
                .andExpect(jsonPath("$.data.existingUser").value(true));
    }

    @Test
    @DisplayName("POST /api/v1/auth/customer/otp/send - Should pass widget header parameters (REQ-AUTH-06)")
    void shouldPassWidgetHeaderParameters() throws Exception {
        CustomerOtpResponse mockResponse = CustomerOtpResponse.builder()
                .email("widget@example.com")
                .expiresInSeconds(300)
                .resendCooldownSeconds(60)
                .message("Verification code has been dispatched")
                .existingUser(false)
                .build();

        when(customerAuthService.sendOtp(any(), eq("wtk_public_key"), eq("https://spa.example.com"), any()))
                .thenReturn(mockResponse);

        CustomerSendOtpRequest request = CustomerSendOtpRequest.builder()
                .email("widget@example.com")
                .build();

        mockMvc.perform(post("/api/v1/auth/customer/otp/send")
                        .header("X-Widget-Key", "wtk_public_key")
                        .header("Origin", "https://spa.example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.data.resendCooldownSeconds").value(60));
    }

    @Test
    @DisplayName("POST /api/v1/auth/customer/otp/send - Should return 400 when email format is invalid")
    void shouldReturn400WhenEmailIsInvalid() throws Exception {
        CustomerSendOtpRequest request = CustomerSendOtpRequest.builder()
                .email("not-an-email")
                .build();

        mockMvc.perform(post("/api/v1/auth/customer/otp/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /api/v1/auth/customer/otp/verify - Should return 200 and return END_USER tokens")
    void shouldVerifyOtpSuccessfully() throws Exception {
        AuthTokenResponse mockResponse = AuthTokenResponse.builder()
                .accessToken("mock-customer-access-token")
                .refreshToken("mock-customer-refresh-token")
                .userId("usr-12345")
                .email("patient@example.com")
                .roles(List.of(UserRole.END_USER_VALUE))
                .primaryRole(UserRole.END_USER_VALUE)
                .targetDashboardUrl("/customer/home")
                .build();

        when(customerAuthService.verifyOtp(any())).thenReturn(mockResponse);

        CustomerVerifyOtpRequest request = CustomerVerifyOtpRequest.builder()
                .email("patient@example.com")
                .otp("123456")
                .build();

        mockMvc.perform(post("/api/v1/auth/customer/otp/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.accessToken").value("mock-customer-access-token"))
                .andExpect(jsonPath("$.data.userId").value("usr-12345"))
                .andExpect(jsonPath("$.data.primaryRole").value("END_USER"));
    }

    @Test
    @DisplayName("POST /api/v1/auth/customer/otp/verify - Should return 400 when OTP is invalid")
    void shouldReturn400WhenOtpIsInvalid() throws Exception {
        when(customerAuthService.verifyOtp(any()))
                .thenThrow(new AuthException(AuthErrorCode.INVALID_OTP, "Invalid verification code"));

        CustomerVerifyOtpRequest request = CustomerVerifyOtpRequest.builder()
                .email("patient@example.com")
                .otp("999999")
                .build();

        mockMvc.perform(post("/api/v1/auth/customer/otp/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("AUTH_013"));
    }

    @Test
    @DisplayName("POST /api/v1/auth/customer/logout - Should return 200 on successful logout")
    void shouldLogoutSuccessfully() throws Exception {
        String requestJson = """
                {
                    "refreshToken": "sample-refresh-token"
                }
                """;

        mockMvc.perform(post("/api/v1/auth/customer/logout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Logged out successfully"));
    }

    @Test
    @DisplayName("POST /api/v1/auth/customer/widget/sso - Should return 200 and session tokens when HMAC signature is valid (REQ-AUTH-08)")
    void shouldVerifyWidgetSsoSuccessfully() throws Exception {
        AuthTokenResponse mockResponse = AuthTokenResponse.builder()
                .accessToken("mock-widget-sso-access-token")
                .refreshToken("mock-widget-sso-refresh-token")
                .userId("usr-sso-999")
                .email("member@clinic.vn")
                .roles(List.of(UserRole.END_USER_VALUE))
                .primaryRole(UserRole.END_USER_VALUE)
                .build();

        when(customerAuthService.authenticateWidgetSso(any(), any(), any(), any()))
                .thenReturn(mockResponse);

        CustomerWidgetSsoRequest request = CustomerWidgetSsoRequest.builder()
                .widgetApiKey("nt_pub_clinic123")
                .externalMemberId("MEM-999")
                .fullName("Nguyễn Văn A")
                .email("member@clinic.vn")
                .phoneNumber("0901234567")
                .timestamp(1795250000L)
                .signature("valid-hmac-signature")
                .build();

        mockMvc.perform(post("/api/v1/auth/customer/widget/sso")
                        .header("X-Widget-Key", "nt_pub_clinic123")
                        .header("Origin", "https://clinic.vn")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(200))
                .andExpect(jsonPath("$.data.accessToken").value("mock-widget-sso-access-token"))
                .andExpect(jsonPath("$.data.userId").value("usr-sso-999"));
    }

    @Test
    @DisplayName("Widget origin enforcement: rejects untrusted Origin + allowlisted body originDomain and omitted origins with HTTP 403")
    void shouldRejectWidgetOriginBypassVectorsWith403() throws Exception {
        String widgetKey = "nt_pub_clinic123";
        String widgetSecret = "nt_sec_supersecret999";
        long nowSeconds = Instant.now().getEpochSecond();

        CentralTenantRepository tenantRepo = mock(CentralTenantRepository.class);
        CentralAllowedDomainRepository allowedDomainRepo = mock(CentralAllowedDomainRepository.class);
        CentralUserRepository userRepo = mock(CentralUserRepository.class);
        OtpService otpService = mock(OtpService.class);
        KeycloakTokenService keycloakTokenService = mock(KeycloakTokenService.class);

        CentralTenant tenant = CentralTenant.builder()
                .id("t-sec-01")
                .tenantCode("clinic_alpha")
                .status(TenantStatus.ACTIVE)
                .widgetApiKey(widgetKey)
                .widgetSecretKey(widgetSecret)
                .build();

        when(tenantRepo.findByWidgetApiKeyAndIsDeletedFalse(widgetKey)).thenReturn(Optional.of(tenant));
        when(allowedDomainRepo.findByTenantId("t-sec-01")).thenReturn(List.of(
                CentralAllowedDomain.builder().id("ad-sec-1").tenantId("t-sec-01").domainName("clinic.vn").build()
        ));

        CustomerAuthServiceImpl realService = new CustomerAuthServiceImpl(
                userRepo,
                otpService,
                keycloakTokenService,
                tenantRepo,
                allowedDomainRepo,
                null
        );
        MockMvc standaloneMvc = MockMvcBuilders.standaloneSetup(new CustomerAuthController(realService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        String sigNoOrigin = CustomerAuthServiceImpl.computeHmacSha256Hex(
                CustomerAuthServiceImpl.buildCanonicalWidgetPayload(
                        widgetKey, "MEM-1", "member@clinic.vn", "", "Member", nowSeconds, ""
                ),
                widgetSecret
        );
        String sigSpoofedOrigin = CustomerAuthServiceImpl.computeHmacSha256Hex(
                CustomerAuthServiceImpl.buildCanonicalWidgetPayload(
                        widgetKey, "MEM-1", "member@clinic.vn", "", "Member", nowSeconds, "https://clinic.vn"
                ),
                widgetSecret
        );

        String ssoNoOriginDomainJson = objectMapper.writeValueAsString(
                CustomerWidgetSsoRequest.builder()
                        .widgetApiKey(widgetKey)
                        .externalMemberId("MEM-1")
                        .fullName("Member")
                        .email("member@clinic.vn")
                        .timestamp(nowSeconds)
                        .signature(sigNoOrigin)
                        .build()
        );
        String ssoSpoofedOriginDomainJson = objectMapper.writeValueAsString(
                CustomerWidgetSsoRequest.builder()
                        .widgetApiKey(widgetKey)
                        .externalMemberId("MEM-1")
                        .fullName("Member")
                        .email("member@clinic.vn")
                        .timestamp(nowSeconds)
                        .signature(sigSpoofedOrigin)
                        .originDomain("https://clinic.vn")
                        .build()
        );
        String otpSpoofedOriginDomainJson = objectMapper.writeValueAsString(
                CustomerSendOtpRequest.builder()
                        .email("member@clinic.vn")
                        .widgetApiKey(widgetKey)
                        .originDomain("https://clinic.vn")
                        .build()
        );

        // Control: untrusted Origin without body originDomain -> 403
        standaloneMvc.perform(post("/api/v1/auth/customer/widget/sso")
                        .header("X-Widget-Key", widgetKey)
                        .header("Origin", "https://untrusted-marker.invalid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ssoNoOriginDomainJson))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("AUTH_020"));

        // Bypass 1: untrusted Origin + allowlisted body originDomain on /widget/sso -> 403
        standaloneMvc.perform(post("/api/v1/auth/customer/widget/sso")
                        .header("X-Widget-Key", widgetKey)
                        .header("Origin", "https://untrusted-marker.invalid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ssoSpoofedOriginDomainJson))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("AUTH_020"));

        // Bypass 2: omitted Origin, Referer, and originDomain on /widget/sso -> 403
        standaloneMvc.perform(post("/api/v1/auth/customer/widget/sso")
                        .header("X-Widget-Key", widgetKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ssoNoOriginDomainJson))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("AUTH_020"));

        // Bypass 3: untrusted Origin + allowlisted body originDomain on /otp/send -> 403
        standaloneMvc.perform(post("/api/v1/auth/customer/otp/send")
                        .header("X-Widget-Key", widgetKey)
                        .header("Origin", "https://untrusted-marker.invalid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(otpSpoofedOriginDomainJson))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("AUTH_020"));

        // Sandboxed iframe Origin: null + allowlisted body originDomain -> 403
        standaloneMvc.perform(post("/api/v1/auth/customer/widget/sso")
                        .header("X-Widget-Key", widgetKey)
                        .header("Origin", "null")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ssoSpoofedOriginDomainJson))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("AUTH_020"));
    }
}
