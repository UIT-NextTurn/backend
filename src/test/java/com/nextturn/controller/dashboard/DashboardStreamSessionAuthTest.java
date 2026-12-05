package com.nextturn.controller.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.config.CorsConfig;
import com.nextturn.config.RestClientConfig;
import com.nextturn.config.ScalarConfig;
import com.nextturn.exception.AppException;
import com.nextturn.exception.GlobalExceptionHandler;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.multitenancy.TenantContextFilter;
import com.nextturn.infrastructure.sse.DashboardStreamRateLimiter;
import com.nextturn.infrastructure.security.TestSecurityConfig;
import com.nextturn.infrastructure.security.config.SecurityConfig;
import com.nextturn.infrastructure.security.filter.DashboardStreamSessionFilter;
import com.nextturn.infrastructure.security.filter.DashboardStreamTokenFilter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import com.nextturn.infrastructure.security.keycloak.KeycloakJwtGrantedAuthoritiesConverter;
import com.nextturn.infrastructure.security.principal.CurrentUserArgumentResolver;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.infrastructure.sse.DashboardStreamRateLimiter;
import com.nextturn.service.dashboard.DashboardExportService;
import com.nextturn.service.dashboard.DashboardSseBroadcaster;
import com.nextturn.service.dashboard.PlatformDashboardService;
import com.nextturn.service.dashboard.TenantDashboardService;
import com.nextturn.service.dashboard.impl.DashboardStreamSessionServiceImpl;
import com.nextturn.service.dashboard.impl.DashboardStreamTokenServiceImpl;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Ticket 3B: browser Dashboard SSE authentication through the opaque {@code nt_stream_session}
 * cookie issued by {@code POST .../overview/stream-session}.
 */
@WebMvcTest(controllers = {TenantDashboardController.class, PlatformDashboardController.class})
@EnableMethodSecurity(prePostEnabled = true)
@Import({
        ScalarConfig.class,
        RestClientConfig.class,
        SecurityConfig.class,
        TestSecurityConfig.class,
        CorsConfig.class,
        TenantContextFilter.class,
        DashboardStreamTokenFilter.class,
        DashboardStreamSessionFilter.class,
        DashboardStreamTokenServiceImpl.class,
        DashboardStreamSessionServiceImpl.class,
        DashboardStreamRateLimiter.class,
        KeycloakJwtAuthenticationConverter.class,
        KeycloakJwtGrantedAuthoritiesConverter.class,
        CurrentUserArgumentResolver.class,
        SecurityContextHelper.class,
        GlobalExceptionHandler.class
})
class DashboardStreamSessionAuthTest {

    private static final String TENANT_CODE = "clinic-alpha";
    private static final String ALLOWED_ORIGIN = "http://localhost:3000";
    private static final String SESSION_COOKIE = "nt_stream_session";
    private static final String TENANT_STREAM_URL = "/api/v1/dashboard/overview/stream";
    private static final String TENANT_SESSION_URL = "/api/v1/dashboard/overview/stream-session";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private KeycloakJwtAuthenticationConverter authenticationConverter;

    @MockitoBean
    private TenantDashboardService tenantDashboardService;

    @MockitoBean
    private DashboardExportService exportService;

    @MockitoBean
    private PlatformDashboardService platformDashboardService;

    @MockitoBean
    private DashboardSseBroadcaster sseBroadcaster;

    @MockitoBean
    private DashboardStreamRateLimiter rateLimiter;

    private AbstractAuthenticationToken authWithRole(String role, String tenantCode) {
        Jwt.Builder builder = Jwt.withTokenValue("mock-jwt-" + role)
                .header("alg", "RS256")
                .subject("user-" + role)
                .claim("email", role.toLowerCase() + "@nextturn.vn")
                .claim("resource_access", Map.of("nextturn-backend", Map.of("roles", List.of(role))))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600));
        if (tenantCode != null) {
            builder.claim("tenant_code", tenantCode);
        }
        return authenticationConverter.convert(builder.build());
    }

    @Test
    @DisplayName("Ticket 3B: mints a long-lived HttpOnly SameSite=Lax nt_stream_session cookie bound to the tenant admin")
    void streamSession_SetsHttpOnlySameSiteLaxCookie() throws Exception {
        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(cookie().exists(SESSION_COOKIE))
                .andExpect(cookie().httpOnly(SESSION_COOKIE, true))
                .andExpect(cookie().sameSite(SESSION_COOKIE, "Lax"))
                .andExpect(cookie().path(SESSION_COOKIE, "/api/v1"));
    }

    @Test
    @DisplayName("Cross-site HTTPS session minting uses SameSite=None; Secure with Path=/api/v1")
    void streamSession_CrossSiteHttps_UsesSameSiteNoneSecure() throws Exception {
        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("Sec-Fetch-Site", "same-site")
                        .header("Origin", "http://127.0.0.1:3000")
                        .header("X-Forwarded-Proto", "https"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Set-Cookie",
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("SameSite=None"),
                                org.hamcrest.Matchers.containsString("Secure"),
                                org.hamcrest.Matchers.containsString("Path=/api/v1"))));
    }

    @Test
    @DisplayName("Ticket 3B: browser EventSource opens the Dashboard stream with only the nt_stream_session cookie")
    void stream_AuthenticatesWithSessionCookieOnly() throws Exception {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(sseBroadcaster.subscribeTenantOverview(TENANT_CODE)).thenReturn(emitter);

        String sessionId = mintSessionCookie();

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "same-origin")
                        .header("Accept", "text/event-stream"))
                .andExpect(status().isOk());

        verify(sseBroadcaster).subscribeTenantOverview(TENANT_CODE);
    }

    @Test
    @DisplayName("Ticket 3B: a single-use bootstrap streamToken still opens the stream via its own filter")
    void stream_AcceptsBootstrapTokenWithoutBearer() throws Exception {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(sseBroadcaster.subscribeTenantOverview(TENANT_CODE)).thenReturn(emitter);

        String bootstrap = mintBootstrapToken();

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .param("streamToken", bootstrap)
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isOk());

        verify(sseBroadcaster).subscribeTenantOverview(TENANT_CODE);
    }

    @Test
    @DisplayName("Ticket 3B: Sec-Fetch-Site: cross-site is rejected with a 403 JSON envelope on SSE and on session minting")
    void crossSite_IsRejectedWithForbiddenJson() throws Exception {
        String sessionId = mintSessionCookie();

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "cross-site")
                        .header(HttpHeaders.ACCEPT, "text/event-stream"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("SYS_009"));

        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("SYS_009"))
                .andExpect(cookie().doesNotExist(SESSION_COOKIE));
    }

    @Test
    @DisplayName("Ticket 3B: an Origin outside cors.allowed-origin-patterns is rejected with a 403 JSON envelope")
    void disallowedOrigin_IsRejectedWithForbiddenJson() throws Exception {
        String sessionId = mintSessionCookie();

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "same-site")
                        .header(HttpHeaders.ORIGIN, "https://evil.example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("SYS_009"));
    }

    @Test
    @DisplayName("Ticket 3B: cross-site is rejected even when the attacker page targets the bootstrap POST with a query token")
    void crossSite_BootstrapPost_IsRejected() throws Exception {
        String bootstrap = mintBootstrapToken();

        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .param("streamToken", bootstrap)
                        .header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("SYS_009"));
    }

    @Test
    @DisplayName("Ticket 3B: DELETE .../stream-session revokes the session and clears the cookie; reconnecting fails with AUTH_023")
    void deleteSession_RevokesAndClearsCookieThenRejectsWithSessionRevoked() throws Exception {
        String sessionId = mintSessionCookie();

        mockMvc.perform(delete(TENANT_SESSION_URL)
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(cookie().maxAge(SESSION_COOKIE, 0));

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("AUTH_023"));
    }

    @Test
    @DisplayName("Ticket 3B: revokeSession(sessionId) on the service rejects the next connect with AUTH_023")
    void serviceRevokeSession_RejectsNextConnectWithSessionRevoked() throws Exception {
        String sessionId = mintSessionCookie();
        streamSessionService.revokeSession(sessionId);

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("AUTH_023"));
    }

    @Test
    @DisplayName("Ticket 3B: revokeAllForUser(userId) rejects every session of that user with AUTH_023")
    void serviceRevokeAllForUser_RejectsAllSessionsOfUser() throws Exception {
        String firstSession = mintSessionCookie();
        String secondSession = mintSessionCookie();
        // Sessions stay resolvable long enough for the filter to recover the revoked user id.
        streamSessionService.revokeAllForUser("user-TENANT_ADMIN");

        for (String sessionId : List.of(firstSession, secondSession)) {
            mockMvc.perform(get(TENANT_STREAM_URL)
                            .cookie(new Cookie(SESSION_COOKIE, sessionId))
                            .header("Sec-Fetch-Site", "same-origin"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.errorCode").value("AUTH_023"));
        }
    }

    @Test
    @DisplayName("Ticket 3B: non-browser Bearer JWT clients keep working with no Origin, Sec-Fetch-Site, or cookie")
    void bearerJwt_WorksWithoutBrowserHeaders() throws Exception {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(sseBroadcaster.subscribeTenantOverview(TENANT_CODE)).thenReturn(emitter);

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE))))
                .andExpect(status().isOk());

        verify(sseBroadcaster).subscribeTenantOverview(TENANT_CODE);
    }

    @Test
    @DisplayName("Ticket 3B: a tenant-scoped session cookie cannot open the platform stream and is cleared")
    void tenantSessionCookie_CannotOpenPlatformStream() throws Exception {
        String sessionId = mintSessionCookie();

        mockMvc.perform(get("/api/v1/central/dashboard/overview/stream")
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isUnauthorized())
                .andExpect(cookie().maxAge(SESSION_COOKIE, 0));
    }

    @Test
    @DisplayName("Ticket 3C: exceeding the per-user cap on POST .../overview/stream-token returns 429 JSON SYS_010 with Retry-After")
    void streamToken_IsGuardedByRateLimiter() throws Exception {
        doThrow(new AppException(SystemErrorCode.RATE_LIMIT_EXCEEDED, "Too many dashboard stream requests"))
                .when(rateLimiter).tryAcquireBootstrap(any());

        mockMvc.perform(post("/api/v1/dashboard/overview/stream-token")
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.RATE_LIMIT_EXCEEDED.code()));
    }

    @Test
    @DisplayName("Ticket 3C: the stream-token route charges the caller's 10/user/min bootstrap budget")
    void streamToken_ChargesRateLimitToCallerIdentity() throws Exception {
        mockMvc.perform(post("/api/v1/dashboard/overview/stream-token")
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE))))
                .andExpect(status().isOk());

        verify(rateLimiter).tryAcquireBootstrap(eq("user-TENANT_ADMIN"));
    }

    @Test
    @DisplayName("Ticket 3C: exceeding the per-user cap on GET .../overview/stream returns 429 JSON SYS_010 with Retry-After")
    void stream_IsGuardedByRateLimiter() throws Exception {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(sseBroadcaster.subscribeTenantOverview(TENANT_CODE)).thenReturn(emitter);
        doThrow(new AppException(SystemErrorCode.RATE_LIMIT_EXCEEDED, "Too many dashboard stream requests"))
                .when(rateLimiter).tryAcquire(any(), any());

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.RATE_LIMIT_EXCEEDED.code()));
    }

    @Test
    @DisplayName("Ticket 3C: the rate limiter sees the first X-Forwarded-For hop as the client IP")
    void stream_ChargesRateLimitToForwardedClientIp() throws Exception {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(sseBroadcaster.subscribeTenantOverview(TENANT_CODE)).thenReturn(emitter);

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("X-Forwarded-For", "203.0.113.77, 10.0.0.1"))
                .andExpect(status().isOk());

        verify(rateLimiter).tryAcquire("user-TENANT_ADMIN", "203.0.113.77");
    }

    @Test
    @DisplayName("Ticket 3C: a successful stream-session exchange never consumes the failed-exchange IP budget")
    void streamSession_SuccessDoesNotConsumeFailedExchangeBudget() throws Exception {
        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNoContent())
                .andExpect(cookie().exists(SESSION_COOKIE));

        verify(rateLimiter, org.mockito.Mockito.never()).tryAcquireFailedExchange(any());
        verify(rateLimiter, org.mockito.Mockito.never()).tryAcquire(any(), any());
    }

    @Test
    @DisplayName("Ticket 3C: a successful bootstrap-token exchange also does not consume the failed-exchange budget")
    void streamSession_BootstrapMintDoesNotConsumeFailedExchangeBudget() throws Exception {
        String bootstrap = mintBootstrapToken();
        clearInvocations(rateLimiter);

        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .param("streamToken", bootstrap)
                        .header("Sec-Fetch-Site", "same-origin")
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE))))
                .andExpect(status().isNoContent());

        verify(rateLimiter, org.mockito.Mockito.never()).tryAcquireFailedExchange(any());
    }

    @Test
    @DisplayName("Ticket 3C: platform stream-token minting is rate limited per superadmin and returns 429 JSON SYS_010")
    void platformStreamToken_IsGuardedByRateLimiter() throws Exception {
        doThrow(new AppException(SystemErrorCode.RATE_LIMIT_EXCEEDED, "Too many dashboard stream requests"))
                .when(rateLimiter).tryAcquireBootstrap(any());

        mockMvc.perform(post("/api/v1/central/dashboard/overview/stream-token")
                        .with(authentication(authWithRole("SUPERADMIN", null))))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.RATE_LIMIT_EXCEEDED.code()));
    }

    @Test
    @DisplayName("Ticket 3C: platform SSE stream read charges the superadmin's rate budget and returns 429 JSON SYS_010 when exhausted")
    void platformStream_IsGuardedByRateLimiter() throws Exception {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(sseBroadcaster.subscribePlatformOverview()).thenReturn(emitter);

        mockMvc.perform(get("/api/v1/central/dashboard/overview/stream")
                        .with(authentication(authWithRole("SUPERADMIN", null))))
                .andExpect(status().isOk());
        verify(rateLimiter).tryAcquire(eq("user-SUPERADMIN"), eq("127.0.0.1"));

        doThrow(new AppException(SystemErrorCode.RATE_LIMIT_EXCEEDED, "Too many dashboard stream requests"))
                .when(rateLimiter).tryAcquire(any(), any());

        mockMvc.perform(get("/api/v1/central/dashboard/overview/stream")
                        .with(authentication(authWithRole("SUPERADMIN", null)))
                        .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.RATE_LIMIT_EXCEEDED.code()));
    }

    @Test
    @DisplayName("Review fix: valid ?streamToken= still succeeds even when a stale/revoked nt_stream_session cookie is present")
    void stream_ValidBootstrapToken_SucceedsAlongsideRevokedCookie() throws Exception {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        when(sseBroadcaster.subscribeTenantOverview(TENANT_CODE)).thenReturn(emitter);

        String revokedSession = mintSessionCookie();
        streamSessionService.revokeSession(revokedSession);
        String freshBootstrap = mintBootstrapToken();

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .param("streamToken", freshBootstrap)
                        .cookie(new Cookie(SESSION_COOKIE, revokedSession))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isOk());

        verify(sseBroadcaster).subscribeTenantOverview(TENANT_CODE);
    }

    @Test
    @DisplayName("Review fix: invalid ?streamToken= plus revoked cookie still returns 401 AUTH_023 SESSION_REVOKED")
    void stream_InvalidBootstrapToken_WithRevokedCookie_ReturnsSessionRevoked() throws Exception {
        String revokedSession = mintSessionCookie();
        streamSessionService.revokeSession(revokedSession);

        mockMvc.perform(get(TENANT_STREAM_URL)
                        .param("streamToken", "bogus-token")
                        .cookie(new Cookie(SESSION_COOKIE, revokedSession))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("AUTH_023"));
    }

    @Test
    @DisplayName("Review fix: POST .../stream-session?streamToken=... works without Bearer JWT and sets nt_stream_session cookie")
    void streamSession_BootstrapQueryTokenWithoutBearer_SetsCookie() throws Exception {
        String bootstrap = mintBootstrapToken();

        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .param("streamToken", bootstrap)
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNoContent())
                .andExpect(cookie().exists(SESSION_COOKIE))
                .andExpect(cookie().httpOnly(SESSION_COOKIE, true));
    }

    @Test
    @DisplayName("JSON-body streamToken on POST .../stream-session authenticates before SecurityConfig and sets the cookie")
    void streamSession_BootstrapBodyTokenWithoutBearer_SetsCookie() throws Exception {
        String bootstrap = mintBootstrapToken();

        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"streamToken\":\"" + bootstrap + "\"}")
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNoContent())
                .andExpect(cookie().exists(SESSION_COOKIE))
                .andExpect(cookie().httpOnly(SESSION_COOKIE, true));
    }

    @Test
    @DisplayName("Review fix: DELETE .../stream-session rejects cross-site Sec-Fetch-Site with 403 JSON SYS_009")
    void deleteSession_CrossSite_IsRejectedWithForbiddenJson() throws Exception {
        String sessionId = mintSessionCookie();

        mockMvc.perform(delete(TENANT_SESSION_URL)
                        .cookie(new Cookie(SESSION_COOKIE, sessionId))
                        .header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.FORBIDDEN.code()));
    }

    @Test
    @DisplayName("Review fix: POST .../stream-session rejects mismatched X-Tenant-Code header against JWT tenant")
    void streamSession_MismatchedTenantHeader_IsRejected() throws Exception {
        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("X-Tenant-Code", "clinic-beta")
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(cookie().doesNotExist(SESSION_COOKIE));
    }

    @Test
    @DisplayName("Review fix: body-less POST .../stream-session without Content-Type succeeds with Bearer + Origin")
    void streamSession_BodylessPostWithoutContentType_Succeeds() throws Exception {
        mockMvc.perform(post(TENANT_SESSION_URL)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNoContent())
                .andExpect(cookie().exists(SESSION_COOKIE))
                .andExpect(cookie().httpOnly(SESSION_COOKIE, true));
    }

    @Test
    @DisplayName("Requirement: stream-session exchange requires Content-Type: application/json")
    void streamSession_RequiresJsonContentType() throws Exception {
        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain")
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.errorCode").value(SystemErrorCode.UNSUPPORTED_MEDIA_TYPE.code()));
    }

    @Test
    @DisplayName("Requirement: a bootstrap token bound to Origin A cannot be exchanged from Origin B")
    void streamSession_BootstrapTokenOriginMismatch_IsRejected() throws Exception {
        String bootstrap = mintBootstrapToken("http://localhost:3000");

        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .param("streamToken", bootstrap)
                        .header("Origin", "http://localhost:5173")
                        .header("Sec-Fetch-Site", "same-site"))
                .andExpect(status().isUnauthorized())
                .andExpect(cookie().doesNotExist(SESSION_COOKIE));
    }

    @Test
    @DisplayName("Requirement: a bootstrap token can be exchanged from the same Origin it was minted for")
    void streamSession_BootstrapTokenSameOrigin_Succeeds() throws Exception {
        String bootstrap = mintBootstrapToken("http://localhost:3000");

        mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .param("streamToken", bootstrap)
                        .header("Origin", "http://localhost:3000")
                        .header("Sec-Fetch-Site", "same-site"))
                .andExpect(status().isNoContent())
                .andExpect(cookie().exists(SESSION_COOKIE));
    }

    private String mintBootstrapToken() throws Exception {
        return mintBootstrapToken(null);
    }

    private String mintBootstrapToken(String origin) throws Exception {
        org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder =
                post("/api/v1/dashboard/overview/stream-token")
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)));
        if (origin != null) {
            builder.header("Origin", origin);
        }
        MvcResult mint = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(mint.getResponse().getContentAsString())
                .path("data").path("streamToken").asText();
    }

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private com.nextturn.service.dashboard.DashboardStreamSessionService streamSessionService;

    private String mintSessionCookie() throws Exception {
        MvcResult mint = mockMvc.perform(post(TENANT_SESSION_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .with(authentication(authWithRole("TENANT_ADMIN", TENANT_CODE)))
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNoContent())
                .andReturn();
        Cookie cookie = mint.getResponse().getCookie(SESSION_COOKIE);
        assertThat(cookie).isNotNull();
        assertThat(cookie.getValue()).isNotBlank();
        return cookie.getValue();
    }
}