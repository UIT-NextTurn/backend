package com.nextturn.helper;

import com.nextturn.dto.dashboard.DashboardStreamSessionRequest;
import com.nextturn.exception.AppException;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.filter.DashboardStreamSessionFilter;
import com.nextturn.infrastructure.security.filter.StreamSessionCookie;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import com.nextturn.infrastructure.sse.DashboardStreamRateLimiter;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import com.nextturn.service.dashboard.DashboardStreamTokenService;
import com.nextturn.util.ClientIpUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

import java.util.List;
import java.util.Optional;

/**
 * Helper bridging dashboard controllers with {@link DashboardStreamSessionService}, bootstrap
 * token exchange, rate limiting, and {@code nt_stream_session} HTTP cookie emission/revocation
 * so controllers remain thin.
 */
public final class DashboardStreamSessionCookieHelper {

    private static final Logger log = LoggerFactory.getLogger(DashboardStreamSessionCookieHelper.class);

    private DashboardStreamSessionCookieHelper() {
    }

    /**
     * Issues an {@code nt_stream_session} cookie bound to the authenticated caller (or bootstrap token)
     * and returns the session metadata response envelope.
     */
    public static ResponseEntity<Void> issueStreamSession(
            DashboardStreamSessionService streamSessionService,
            DashboardStreamSessionFilter streamSessionFilter,
            DashboardStreamRateLimiter streamRateLimiter,
            boolean cookieSecure,
            StreamSessionCookie scope,
            AuthenticatedUser currentUser,
            Authentication authentication,
            DashboardStreamSessionRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (streamSessionService == null) {
            throw new AppException(SystemErrorCode.INTERNAL_ERROR, "Dashboard stream sessions are not available");
        }

        DashboardStreamTokenService.StreamScope streamScope = scope.scope();
        Optional<DashboardStreamTokenService.ConsumedStreamPrincipal> bootstrap = streamSessionFilter != null
                ? streamSessionFilter.consumeBootstrapToken(request, body != null ? body.streamToken() : null, streamScope)
                : Optional.empty();

        String userId;
        String email;
        String tenantCode = null;
        List<String> authorities;

        if (bootstrap.isPresent()) {
            DashboardStreamTokenService.ConsumedStreamPrincipal principal = bootstrap.get();
            userId = principal.userId();
            email = principal.email();
            tenantCode = principal.tenantCode();
            authorities = principal.authorities();
        } else {
            if (currentUser == null && authentication == null) {
                // Only failed exchanges consume the per-IP budget; successful ones never do.
                if (streamRateLimiter != null) {
                    streamRateLimiter.tryAcquireFailedExchange(ClientIpUtil.resolve(request));
                }
                throw new AppException(SystemErrorCode.UNAUTHORIZED);
            }
            userId = currentUser != null ? currentUser.userId() : authentication.getName();
            email = currentUser != null ? currentUser.email() : null;
            authorities = authentication != null
                    ? authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList()
                    : List.of();
            if (streamScope == DashboardStreamTokenService.StreamScope.TENANT_DASHBOARD) {
                tenantCode = (currentUser != null && currentUser.tenantId() != null && !currentUser.tenantId().isBlank())
                        ? currentUser.tenantId().trim()
                        : TenantContextHolder.getTenantCode();
            }
        }

        DashboardStreamSessionService.IssuedSession issued = streamSessionService.issueSession(
                userId, email, tenantCode, streamScope, authorities);

        scope.writeCookie(request, response, issued.sessionId(), issued.expiresInSeconds(), cookieSecure);
        LogContract.info(log, LogDomain.SECURITY, "sse_stream_session_cookie_issued")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .field("scope", streamScope.name())
                .emit();

        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    /**
     * Revokes the {@code nt_stream_session} session presented on the request and clears the cookie.
     */
    public static ResponseEntity<Void> revokeStreamSession(
            DashboardStreamSessionService streamSessionService,
            boolean cookieSecure,
            StreamSessionCookie scope,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String sessionId = StreamSessionCookie.readSessionId(request);
        if (sessionId != null && streamSessionService != null) {
            streamSessionService.revokeSession(sessionId);
        }
        scope.clearCookie(request, response, cookieSecure);
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }
}
