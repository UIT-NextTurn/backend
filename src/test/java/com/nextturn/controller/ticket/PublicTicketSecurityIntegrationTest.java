package com.nextturn.controller.ticket;

import com.nextturn.config.CorsConfig;
import com.nextturn.config.RestClientConfig;
import com.nextturn.config.ScalarConfig;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.enums.TicketCustomerType;
import com.nextturn.enums.TicketStatus;
import com.nextturn.exception.GlobalExceptionHandler;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.security.PublicTicketRateLimiter;
import com.nextturn.infrastructure.security.TestSecurityConfig;
import com.nextturn.infrastructure.security.config.SecurityConfig;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtGrantedAuthoritiesConverter;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.service.ticket.PublicTicketAccessTokenService;
import com.nextturn.service.ticket.TenantTicketService;
import com.nextturn.service.ticket.impl.PublicTicketAccessTokenServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Spring Security MockMvc regression tests verifying:
 * <ul>
 *     <li>Unauthenticated {@code GET /api/v1/public/tickets/{code}} omits all customer/staff PII and {@code feedbackToken}.</li>
 *     <li>Capability token ({@code X-Ticket-Access-Token}) or owning {@code END_USER} JWT unlocks {@code feedbackToken} and {@code appointmentCode} without exposing PII.</li>
 *     <li>Unauthenticated {@code GET /api/v1/public/tickets/recover} is rejected with HTTP 401; invalid/mismatched OTP assertions are rejected with HTTP 403.</li>
 *     <li>Authenticated staff {@code GET /api/v1/tickets/{code}} retains full operational PII fields.</li>
 *     <li>Direct backend rate limiting on {@code /api/v1/public/tickets/*} returns HTTP 429 when thresholds are exceeded.</li>
 * </ul>
 */
@WebMvcTest(controllers = {PublicTicketController.class, TenantTicketController.class})
@EnableMethodSecurity(prePostEnabled = true)
@TestPropertySource(properties = {
        "nextturn.ticket.access-token.secret=test-ticket-capability-secret-32bytes!",
        "nextturn.ticket.access-token.ttl-seconds=3600",
        "nextturn.ticket.recovery-assertion.ttl-seconds=300",
        "nextturn.public-ticket.rate-limit.details-max-per-ip-per-minute=3",
        "nextturn.public-ticket.rate-limit.recover-max-per-ip-per-minute=5",
        "nextturn.public-ticket.rate-limit.recover-max-per-phone-per-window=5"
})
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
        GlobalExceptionHandler.class,
        PublicTicketAccessTokenServiceImpl.class,
        PublicTicketRateLimiter.class
})
class PublicTicketSecurityIntegrationTest {

    private static final String TENANT_CODE = "tenant-alpha";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private KeycloakJwtAuthenticationConverter authenticationConverter;

    @Autowired
    private PublicTicketAccessTokenService accessTokenService;

    @MockitoBean
    private TenantTicketService ticketService;

    private TicketResponse sampleFullTicket() {
        return TicketResponse.builder()
                .id("tkt-uuid-001")
                .ticketCode("A-001")
                .sequenceNumber(1)
                .workDate(LocalDate.of(2026, 6, 15))
                .serviceId("srv-001")
                .serviceCode("SVC-0001")
                .serviceName("Khám Nội")
                .serviceStandardDuration(15)
                .customerType(TicketCustomerType.APPOINTMENT)
                .customerName("Nguyễn Văn A")
                .customerPhone("0000000001")
                .appointmentId("apt-uuid-001")
                .appointmentCode("NT-2026-0001")
                .counterStaffId("staff-uuid-001")
                .counterStaffName("Trần Thị Quầy")
                .counterLabel("Quầy 1")
                .providerId("prov-uuid-001")
                .providerName("BS. Lê Minh")
                .status(TicketStatus.COMPLETED)
                .currentServingNumber("A-001")
                .queuePosition(0L)
                .peopleAheadCount(0L)
                .estimatedWaitMinutes(0L)
                .approachingTurnAlert(false)
                .feedbackToken("fb-secret-one-time-token-999")
                .feedbackExpiresAt(LocalDateTime.of(2026, 6, 16, 12, 0))
                .issuedAt(LocalDateTime.of(2026, 6, 15, 8, 30))
                .build();
    }

    private AbstractAuthenticationToken endUserAuth(String userId, String phoneNumber) {
        Jwt jwt = Jwt.withTokenValue("mock-end-user-jwt-" + userId)
                .header("alg", "RS256")
                .subject(userId)
                .claim("phone_number", phoneNumber)
                .claim("resource_access", Map.of("nextturn-backend", Map.of("roles", List.of("END_USER"))))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
        return authenticationConverter.convert(jwt);
    }

    private AbstractAuthenticationToken staffAuth(String tenantCode) {
        Jwt jwt = Jwt.withTokenValue("mock-staff-jwt")
                .header("alg", "RS256")
                .subject("staff-user-1")
                .claim("tenant_code", tenantCode)
                .claim("resource_access", Map.of("nextturn-backend", Map.of("roles", List.of("COUNTER_STAFF"))))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
        return authenticationConverter.convert(jwt);
    }

    @Test
    @DisplayName("Unauthenticated GET /api/v1/public/tickets/A-001 omits all PII and feedbackToken")
    void unauthenticatedGetTicketDetails_OmitsPiiAndFeedbackToken() throws Exception {
        when(ticketService.getTicketDetails("A-001")).thenReturn(sampleFullTicket());

        mockMvc.perform(get("/api/v1/public/tickets/A-001")
                        .param("tenantCode", TENANT_CODE)
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.1");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticketCode").value("A-001"))
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.currentServingNumber").value("A-001"))
                .andExpect(jsonPath("$.data.counterLabel").value("Quầy 1"))
                .andExpect(jsonPath("$.data.serviceName").value("Khám Nội"))
                .andExpect(jsonPath("$.data.id").doesNotExist())
                .andExpect(jsonPath("$.data.customerName").doesNotExist())
                .andExpect(jsonPath("$.data.customerPhone").doesNotExist())
                .andExpect(jsonPath("$.data.appointmentId").doesNotExist())
                .andExpect(jsonPath("$.data.appointmentCode").doesNotExist())
                .andExpect(jsonPath("$.data.counterStaffId").doesNotExist())
                .andExpect(jsonPath("$.data.counterStaffName").doesNotExist())
                .andExpect(jsonPath("$.data.providerId").doesNotExist())
                .andExpect(jsonPath("$.data.providerName").doesNotExist())
                .andExpect(jsonPath("$.data.feedbackToken").doesNotExist())
                .andExpect(jsonPath("$.data.feedbackExpiresAt").doesNotExist());
    }

    @Test
    @DisplayName("Invalid or cross-tenant X-Ticket-Access-Token returns queue status only without PII or feedbackToken")
    void invalidCapabilityToken_ReturnsPublicStatusOnly() throws Exception {
        TicketResponse full = sampleFullTicket();
        when(ticketService.getTicketDetails("A-001")).thenReturn(full);
        String crossTenantToken = accessTokenService.issueAccessToken("tenant-beta", full);

        mockMvc.perform(get("/api/v1/public/tickets/A-001")
                        .param("tenantCode", TENANT_CODE)
                        .header(PublicTicketController.X_TICKET_ACCESS_TOKEN_HEADER, crossTenantToken)
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.2");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticketCode").value("A-001"))
                .andExpect(jsonPath("$.data.customerName").doesNotExist())
                .andExpect(jsonPath("$.data.customerPhone").doesNotExist())
                .andExpect(jsonPath("$.data.appointmentCode").doesNotExist())
                .andExpect(jsonPath("$.data.feedbackToken").doesNotExist());
    }

    @Test
    @DisplayName("Valid X-Ticket-Access-Token unlocks feedbackToken and appointmentCode while still omitting PII")
    void validCapabilityToken_UnlocksFeedbackTokenWithoutPii() throws Exception {
        TicketResponse full = sampleFullTicket();
        when(ticketService.getTicketDetails("A-001")).thenReturn(full);
        String validToken = accessTokenService.issueAccessToken(TENANT_CODE, full);

        mockMvc.perform(get("/api/v1/public/tickets/A-001")
                        .param("tenantCode", TENANT_CODE)
                        .header(PublicTicketController.X_TICKET_ACCESS_TOKEN_HEADER, validToken)
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.3");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticketCode").value("A-001"))
                .andExpect(jsonPath("$.data.feedbackToken").value("fb-secret-one-time-token-999"))
                .andExpect(jsonPath("$.data.appointmentCode").value("NT-2026-0001"))
                .andExpect(jsonPath("$.data.customerName").doesNotExist())
                .andExpect(jsonPath("$.data.customerPhone").doesNotExist())
                .andExpect(jsonPath("$.data.counterStaffName").doesNotExist())
                .andExpect(jsonPath("$.data.providerName").doesNotExist());
    }

    @Test
    @DisplayName("Authenticated END_USER matching ticket phone unlocks feedbackToken; non-owner receives queue metrics only")
    void authenticatedEndUserOwnershipCheck() throws Exception {
        when(ticketService.getTicketDetails("A-001")).thenReturn(sampleFullTicket());

        mockMvc.perform(get("/api/v1/public/tickets/A-001")
                        .param("tenantCode", TENANT_CODE)
                        .with(authentication(endUserAuth("owner-1", "0000000001")))
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.4");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.feedbackToken").value("fb-secret-one-time-token-999"))
                .andExpect(jsonPath("$.data.appointmentCode").value("NT-2026-0001"))
                .andExpect(jsonPath("$.data.customerName").doesNotExist())
                .andExpect(jsonPath("$.data.customerPhone").doesNotExist());

        mockMvc.perform(get("/api/v1/public/tickets/A-001")
                        .param("tenantCode", TENANT_CODE)
                        .with(authentication(endUserAuth("other-2", "0999888777")))
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.5");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticketCode").value("A-001"))
                .andExpect(jsonPath("$.data.feedbackToken").doesNotExist())
                .andExpect(jsonPath("$.data.appointmentCode").doesNotExist());
    }

    @Test
    @DisplayName("Unauthenticated GET /api/v1/public/tickets/recover is rejected with HTTP 401")
    void unauthenticatedRecoverTickets_RejectedWith401() throws Exception {
        mockMvc.perform(get("/api/v1/public/tickets/recover")
                        .param("tenantCode", TENANT_CODE)
                        .param("customerPhone", "0000000001")
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.6");
                            return req;
                        }))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("SYS_008"));
    }

    @Test
    @DisplayName("Invalid or mismatched phone verification token on recover is rejected with HTTP 403")
    void invalidOrMismatchedRecoveryToken_RejectedWith403() throws Exception {
        String validTokenForOtherPhone = accessTokenService.issuePhoneVerificationToken(TENANT_CODE, "0909999999");

        mockMvc.perform(get("/api/v1/public/tickets/recover")
                        .param("tenantCode", TENANT_CODE)
                        .param("customerPhone", "0000000001")
                        .header(PublicTicketController.X_PHONE_VERIFICATION_TOKEN_HEADER, "NTPV.invalid.sig")
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.7");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("SYS_009"));

        mockMvc.perform(get("/api/v1/public/tickets/recover")
                        .param("tenantCode", TENANT_CODE)
                        .param("customerPhone", "0000000001")
                        .header(PublicTicketController.X_PHONE_VERIFICATION_TOKEN_HEADER, validTokenForOtherPhone)
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.8");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("SYS_009"));
    }

    @Test
    @DisplayName("Valid X-Phone-Verification-Token recovers tickets with fresh ticketAccessToken and strips PII")
    void validPhoneVerificationToken_RecoversTicketsWithoutPii() throws Exception {
        when(ticketService.recoverTicketsByPhoneToday("0000000001")).thenReturn(List.of(sampleFullTicket()));
        String verificationToken = accessTokenService.issuePhoneVerificationToken(TENANT_CODE, "0000000001");

        mockMvc.perform(get("/api/v1/public/tickets/recover")
                        .param("tenantCode", TENANT_CODE)
                        .param("customerPhone", "0000000001")
                        .header(PublicTicketController.X_PHONE_VERIFICATION_TOKEN_HEADER, verificationToken)
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.9");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].ticketCode").value("A-001"))
                .andExpect(jsonPath("$.data[0].ticketAccessToken").isNotEmpty())
                .andExpect(jsonPath("$.data[0].customerName").doesNotExist())
                .andExpect(jsonPath("$.data[0].customerPhone").doesNotExist())
                .andExpect(jsonPath("$.data[0].counterStaffName").doesNotExist())
                .andExpect(jsonPath("$.data[0].providerName").doesNotExist());
    }

    @Test
    @DisplayName("Authenticated staff GET /api/v1/tickets/A-001 still returns full operational TicketResponse")
    void authenticatedStaffTicketDetails_RetainsFullOperationalFields() throws Exception {
        when(ticketService.getTicketDetails("A-001")).thenReturn(sampleFullTicket());

        mockMvc.perform(get("/api/v1/tickets/A-001")
                        .header("X-Tenant-Code", TENANT_CODE)
                        .with(authentication(staffAuth(TENANT_CODE))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticketCode").value("A-001"))
                .andExpect(jsonPath("$.data.customerName").value("Nguyễn Văn A"))
                .andExpect(jsonPath("$.data.customerPhone").value("0000000001"))
                .andExpect(jsonPath("$.data.counterStaffName").value("Trần Thị Quầy"))
                .andExpect(jsonPath("$.data.providerName").value("BS. Lê Minh"));
    }

    @Test
    @DisplayName("Direct backend rate limit enforces HTTP 429 on /api/v1/public/tickets/{code}")
    void publicTicketDetailsRateLimit_Returns429WhenExceeded() throws Exception {
        when(ticketService.getTicketDetails("A-001")).thenReturn(sampleFullTicket());

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v1/public/tickets/A-001")
                            .param("tenantCode", TENANT_CODE)
                            .with(req -> {
                                req.setRemoteAddr("10.10.0.99");
                                return req;
                            }))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(get("/api/v1/public/tickets/A-001")
                        .param("tenantCode", TENANT_CODE)
                        .with(req -> {
                            req.setRemoteAddr("10.10.0.99");
                            return req;
                        }))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.errorCode").value("SYS_010"));
    }
}
