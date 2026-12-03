package com.nextturn.infrastructure.security.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nextturn.constant.DashboardEndpointConstant;
import com.nextturn.dto.BaseResponse;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import com.nextturn.service.dashboard.DashboardStreamSessionService.ConsumedStreamSession;
import com.nextturn.service.dashboard.DashboardStreamTokenService;
import com.nextturn.service.dashboard.DashboardStreamTokenService.ConsumedStreamPrincipal;
import com.nextturn.service.dashboard.DashboardStreamTokenService.StreamScope;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * Security filter authenticating browser Dashboard SSE handshakes through the opaque
 * {@code nt_stream_session} {@code HttpOnly} cookie.
 * <p>
 * Runs after {@link DashboardStreamTokenFilter} and before {@code BearerTokenAuthenticationFilter}:
 * when an {@code Authorization} header is present the Bearer path wins untouched. When a valid session
 * cookie is present a scoped {@link JwtAuthenticationToken} is installed so {@code TenantContextFilter},
 * {@code @RequireTenantAdmin}, {@code @RequireSuperAdmin}, and {@code SecurityContextHelper} behave
 * exactly as for real JWTs.
 * <p>
 * Origin and {@code Sec-Fetch-Site} enforcement happens ahead of this filter in
 * {@link DashboardStreamOriginValidator}.
 */
@Component
public class DashboardStreamSessionFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DashboardStreamSessionFilter.class);
    private static final String STREAM_TOKEN_PARAM = DashboardStreamTokenFilter.STREAM_TOKEN_PARAM;
    private static final String TENANT_STREAM_URI =
            DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM;
    private static final String PLATFORM_STREAM_URI =
            DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM;
    private static final String TENANT_SESSION_URI =
            DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION;
    private static final String PLATFORM_SESSION_URI =
            DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION;

    private final DashboardStreamSessionService streamSessionService;
    private final DashboardStreamTokenService streamTokenService;
    private final ObjectMapper objectMapper;

    @Autowired
    public DashboardStreamSessionFilter(
            @Autowired(required = false) DashboardStreamSessionService streamSessionService,
            @Autowired(required = false) DashboardStreamTokenService streamTokenService,
            @Autowired(required = false) ObjectMapper objectMapper
    ) {
        this.streamSessionService = streamSessionService;
        this.streamTokenService = streamTokenService;
        this.objectMapper = objectMapper != null ? objectMapper : defaultObjectMapper();
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        String uri = UrlPathHelper.defaultInstance.getRequestUri(request);
        StreamSessionCookie cookieBinding = StreamSessionCookie.forUri(uri);

        if (cookieBinding == null || hasBearerHeader(request)) {
            // Bearer JWT and non-dashboard requests are authenticated elsewhere.
            filterChain.doFilter(request, response);
            return;
        }

        if (streamSessionService != null && isAuthenticatingRequest(request, uri)) {
            SessionOutcome outcome = resolveSessionCookie(request, cookieBinding);
            // Stream reads authenticate via the cookie; other dashboard calls (e.g. DELETE stream-session)
            // proceed with the installed context so the endpoint rules decide.
            if (outcome.session() != null) {
                installAuthentication(outcome.session());
            } else if (outcome.sessionId() != null && !isBootstrapTokenUsable(request, cookieBinding)) {
                // The client presented a session cookie that is no longer valid (revoked or expired).
                cookieBinding.clearCookie(request, response);
                if (isExplicitlyRevoked(outcome)) {
                    LogContract.warn(log, LogDomain.SECURITY, "sse_stream_session_rejected")
                            .outcome(LogOutcome.REJECTED)
                            .field("reason", AuthErrorCode.SESSION_REVOKED.code())
                            .emit();
                    writeError(
                            response,
                            AuthErrorCode.SESSION_REVOKED.httpStatus(),
                            AuthErrorCode.SESSION_REVOKED.message(),
                            AuthErrorCode.SESSION_REVOKED.code()
                    );
                    return;
                }
                // Unknown / expired: fall through so the entry point produces a generic 401.
            }
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Consumes an optional bootstrap {@code streamToken} supplied as JSON body field or query parameter.
     * The bootstrap token is single-use and bound to {@code scope}.
     */
    public Optional<ConsumedStreamPrincipal> consumeBootstrapToken(
            HttpServletRequest request,
            String bodyStreamToken,
            StreamScope scope
    ) {
        if (streamTokenService == null) {
            return Optional.empty();
        }
        String rawToken = bodyStreamToken;
        if (rawToken == null || rawToken.isBlank()) {
            rawToken = request.getParameter(STREAM_TOKEN_PARAM);
        }
        return streamTokenService.consumeToken(rawToken, scope);
    }

    // -------------------------------------------------------------------------
    // Cookie session resolution
    // -------------------------------------------------------------------------

    private SessionOutcome resolveSessionCookie(HttpServletRequest request, StreamSessionCookie binding) {
        String sessionId = StreamSessionCookie.readSessionId(request);
        if (sessionId == null) {
            return SessionOutcome.absent();
        }
        Optional<ConsumedStreamSession> resolved = streamSessionService.resolveSession(sessionId);
        if (resolved.isEmpty()) {
            // Recover the bound user from the snapshot so a revoked-user marker is still attributable.
            String boundUserId = streamSessionService.inspectSession(sessionId)
                    .map(ConsumedStreamSession::userId)
                    .orElse(null);
            return SessionOutcome.invalid(sessionId, boundUserId);
        }
        ConsumedStreamSession session = resolved.get();
        if (session.scope() != binding.scope()) {
            LogContract.warn(log, LogDomain.SECURITY, "sse_stream_session_scope_mismatch")
                    .outcome(LogOutcome.REJECTED)
                    .field("scope", session.scope().name())
                    .field("expected", binding.scope().name())
                    .emit();
            return SessionOutcome.invalid(sessionId, session.userId());
        }
        return SessionOutcome.valid(session);
    }

    /**
     * True once the service has tombstoned the session (individually or through a revoked-user marker);
     * an unknown-but-never-revoked identifier stays a plain 401.
     */
    private boolean isExplicitlyRevoked(SessionOutcome outcome) {
        return streamSessionService.isSessionRevoked(outcome.sessionId(), outcome.userId());
    }

    private boolean isBootstrapTokenUsable(HttpServletRequest request, StreamSessionCookie binding) {
        if (streamTokenService == null) {
            return false;
        }
        String rawToken = request.getParameter(STREAM_TOKEN_PARAM);
        return rawToken != null && !rawToken.isBlank()
                && streamTokenService.consumeToken(rawToken, binding.scope()).isPresent();
    }

    /**
     * True for the two SSE stream reads (cookie authenticates the connection) and for
     * {@code DELETE .../stream-session} (cookie identifies the session being revoked).
     */
    private boolean isAuthenticatingRequest(HttpServletRequest request, String uri) {
        if (HttpMethod.GET.matches(request.getMethod())) {
            return isStreamReadUri(uri);
        }
        return HttpMethod.DELETE.matches(request.getMethod())
                && (TENANT_SESSION_URI.equals(uri) || PLATFORM_SESSION_URI.equals(uri));
    }

    private boolean isStreamReadUri(String uri) {
        return TENANT_STREAM_URI.equals(uri) || PLATFORM_STREAM_URI.equals(uri);
    }

    void installAuthentication(ConsumedStreamSession session) {
        String subject = (session.userId() != null && !session.userId().isBlank()) ? session.userId() : "sse-user";
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Jwt.Builder jwtBuilder = Jwt.withTokenValue("sse-stream-session")
                .header("alg", "none")
                .subject(subject)
                .claim("stream_session_id", session.sessionId())
                .claim("stream_scope", session.scope().name())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(60));

        if (session.email() != null && !session.email().isBlank()) {
            jwtBuilder.claim("email", session.email());
        }
        if (session.tenantCode() != null && !session.tenantCode().isBlank()) {
            jwtBuilder.claim("tenant_code", session.tenantCode());
        }

        List<SimpleGrantedAuthority> authorities = (session.authorities() == null ? List.<String>of() : session.authorities())
                .stream()
                .map(SimpleGrantedAuthority::new)
                .toList();

        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwtBuilder.build(), authorities, subject));

        LogContract.debug(log, LogDomain.SECURITY, "sse_stream_session_authenticated")
                .outcome(LogOutcome.SUCCESS)
                .tenant(session.tenantCode())
                .field("scope", session.scope().name())
                .emit();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private void writeError(HttpServletResponse response, HttpStatus status, String message, String errorCode)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        BaseResponse<Object> body = BaseResponse.error(status.value(), message, errorCode);
        objectMapper.writeValue(response.getWriter(), body);
    }

    private boolean hasBearerHeader(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        return authHeader != null && !authHeader.isBlank();
    }

    private static ObjectMapper defaultObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /**
     * Result of reading the session cookie.
     *
     * @param session   resolved session, {@code null} unless valid
     * @param sessionId raw identifier when a cookie was supplied
     * @param userId    bound user when it could be recovered from the (expired) snapshot
     */
    private record SessionOutcome(ConsumedStreamSession session, String sessionId, String userId) {

        static SessionOutcome absent() {
            return new SessionOutcome(null, null, null);
        }

        static SessionOutcome valid(ConsumedStreamSession session) {
            return new SessionOutcome(session, session.sessionId(), session.userId());
        }

        static SessionOutcome invalid(String sessionId, String userId) {
            return new SessionOutcome(null, sessionId, userId);
        }
    }
}