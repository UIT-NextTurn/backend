package com.nextturn.exception;

import com.nextturn.config.CorsConfig;
import com.nextturn.config.RestClientConfig;
import com.nextturn.config.ScalarConfig;
import com.nextturn.controller.dashboard.PlatformDashboardController;
import com.nextturn.controller.dashboard.TenantDashboardController;
import com.nextturn.controller.queue.PublicLobbyQueueController;
import com.nextturn.controller.ticket.PublicTicketController;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.security.TestSecurityConfig;
import com.nextturn.infrastructure.security.config.SecurityConfig;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtGrantedAuthoritiesConverter;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.service.dashboard.DashboardExportService;
import com.nextturn.service.dashboard.DashboardSseBroadcaster;
import com.nextturn.service.dashboard.PlatformDashboardService;
import com.nextturn.service.dashboard.TenantDashboardService;
import com.nextturn.service.queue.TenantQueueCallingService;
import com.nextturn.service.ticket.TenantTicketService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        PublicLobbyQueueController.class,
        PublicTicketController.class,
        TenantDashboardController.class,
        PlatformDashboardController.class
})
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
class SseErrorEnvelopeAndSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private KeycloakJwtAuthenticationConverter authenticationConverter;

    @MockitoBean
    private TenantQueueCallingService queueCallingService;

    @MockitoBean
    private TenantTicketService ticketService;

    @MockitoBean
    private TenantDashboardService tenantDashboardService;

    @MockitoBean
    private DashboardExportService exportService;

    @MockitoBean
    private PlatformDashboardService platformDashboardService;

    @MockitoBean
    private DashboardSseBroadcaster sseBroadcaster;

    private AbstractAuthenticationToken authWithRole(String role) {
        Jwt jwt = Jwt.withTokenValue("mock-jwt-" + role)
                .header("alg", "RS256")
                .subject("user-" + role)
                .claim("tenant_code", "shop-b")
                .claim("resource_access", Map.of("nextturn-backend", Map.of("roles", List.of(role))))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
        return authenticationConverter.convert(jwt);
    }

    @Test
    @DisplayName("Lobby SSE DB error with Accept: text/event-stream returns 500 JSON SYS_005 instead of 406/401")
    void lobbyStreamDatabaseErrorReturnsJson500() throws Exception {
        when(queueCallingService.subscribeToLobbyDisplay())
                .thenThrow(new BadSqlGrammarException("lobby", "SELECT ...", new SQLException("Unknown column")));

        mockMvc.perform(get("/api/v1/public/queue/display/stream")
                        .param("tenantCode", "shop-b")
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.DATABASE_ERROR.code()));
    }

    @Test
    @DisplayName("SSE rate limit exceeded with Accept: text/event-stream returns 429 JSON SYS_010 with Retry-After")
    void sseRateLimitReturnsJson429WithRetryAfter() throws Exception {
        when(queueCallingService.subscribeToLobbyDisplay())
                .thenThrow(new AppException(SystemErrorCode.RATE_LIMIT_EXCEEDED, "Limit reached"));

        mockMvc.perform(get("/api/v1/public/queue/display/stream")
                        .param("tenantCode", "shop-b")
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.RATE_LIMIT_EXCEEDED.code()));
    }

    @Test
    @DisplayName("Public SSE missing tenant context with Accept: text/event-stream returns 400 JSON TENANT_008")
    void lobbyStreamMissingTenantReturnsJson400() throws Exception {
        when(queueCallingService.subscribeToLobbyDisplay())
                .thenThrow(new TenantException(TenantErrorCode.TENANT_CONTEXT_MISSING));

        mockMvc.perform(get("/api/v1/public/queue/display/stream")
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value(TenantErrorCode.TENANT_CONTEXT_MISSING.code()));
    }

    @Test
    @DisplayName("Dashboard SSE 401 and 403 security rejections return standard JSON error envelope")
    void dashboardSseSecurityErrorsReturnJsonEnvelope() throws Exception {
        mockMvc.perform(get("/api/v1/dashboard/overview/stream")
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.UNAUTHORIZED.code()));

        mockMvc.perform(get("/api/v1/dashboard/overview/stream")
                        .with(authentication(authWithRole("COUNTER_STAFF")))
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.FORBIDDEN.code()));
    }

    @Test
    @DisplayName("All four SSE stream routes return Cache-Control: no-cache, no-transform and X-Accel-Buffering: no")
    void allFourSseStreamsEmitProxySafeHeaders() throws Exception {
        SseEmitter completedEmitter = new SseEmitter(0L);
        completedEmitter.complete();

        when(queueCallingService.subscribeToLobbyDisplay()).thenReturn(completedEmitter);
        when(ticketService.subscribeToTicketStream("A-001")).thenReturn(completedEmitter);
        when(sseBroadcaster.subscribeTenantOverview("shop-b")).thenReturn(completedEmitter);
        when(sseBroadcaster.subscribePlatformOverview()).thenReturn(completedEmitter);

        mockMvc.perform(get("/api/v1/public/queue/display/stream").param("tenantCode", "shop-b"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform"))
                .andExpect(header().string("X-Accel-Buffering", "no"));

        mockMvc.perform(get("/api/v1/public/tickets/A-001/stream").param("tenantCode", "shop-b"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform"))
                .andExpect(header().string("X-Accel-Buffering", "no"));

        mockMvc.perform(get("/api/v1/dashboard/overview/stream")
                        .with(authentication(authWithRole("TENANT_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform"))
                .andExpect(header().string("X-Accel-Buffering", "no"));

        mockMvc.perform(get("/api/v1/central/dashboard/overview/stream")
                        .with(authentication(authWithRole("SUPERADMIN"))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform"))
                .andExpect(header().string("X-Accel-Buffering", "no"));
    }

    @Test
    @DisplayName("CORS preflight permits X-Tenant-Code and Last-Event-ID on SSE streams with credentials")
    void corsPreflightPermitsLastEventIdAndTenantCode() throws Exception {
        mockMvc.perform(options("/api/v1/public/queue/display/stream")
                        .param("tenantCode", "shop-b")
                        .header(HttpHeaders.ORIGIN, "http://localhost:3000")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "X-Tenant-Code, Last-Event-ID"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:3000"))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"));
    }

    @Test
    @DisplayName("CORS preflight permits X-Tenant-Code, Last-Event-ID, explicit origin, and credentials on both dashboard stream routes")
    void corsPreflightPermitsDashboardStreamHeadersWithCredentials() throws Exception {
        for (String url : List.of(
                "/api/v1/dashboard/overview/stream",
                "/api/v1/central/dashboard/overview/stream")) {
            mockMvc.perform(options(url)
                            .header(HttpHeaders.ORIGIN, "http://localhost:3000")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "X-Tenant-Code, Last-Event-ID"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:3000"))
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"))
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS,
                            org.hamcrest.Matchers.allOf(
                                    org.hamcrest.Matchers.containsString("X-Tenant-Code"),
                                    org.hamcrest.Matchers.containsString("Last-Event-ID")
                            )));
        }
    }

    @Test
    @DisplayName("Standard Spring MVC 400, 404, and 415 errors return consistent JSON envelopes")
    void mvcClientErrorsReturnStructured4xxJson() throws Exception {
        mockMvc.perform(get("/api/v1/public/tickets/recover").param("tenantCode", "shop-b"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.INVALID_PARAMETER.code()));

        mockMvc.perform(post("/api/v1/public/tickets")
                        .param("tenantCode", "shop-b")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.VALIDATION_ERROR.code()));

        mockMvc.perform(post("/api/v1/public/tickets")
                        .param("tenantCode", "shop-b")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.UNSUPPORTED_MEDIA_TYPE.code()));

        mockMvc.perform(get("/api/v1/public/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.RESOURCE_NOT_FOUND.code()));
    }
}
