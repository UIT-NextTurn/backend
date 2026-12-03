package com.nextturn.controller;

import com.nextturn.constant.TenantHeaderConstant;
import com.nextturn.dto.BaseResponse;
import com.nextturn.dto.dashboard.DashboardStreamSessionRequest;
import com.nextturn.dto.dashboard.DashboardStreamSessionResponse;
import com.nextturn.exception.AppException;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.exception.auth.AuthException;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.security.filter.DashboardStreamSessionFilter;
import com.nextturn.infrastructure.security.filter.StreamSessionCookie;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import com.nextturn.infrastructure.security.service.SecurityContextHelper;
import com.nextturn.infrastructure.sse.DashboardStreamRateLimiter;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import com.nextturn.service.dashboard.DashboardStreamTokenService;
import com.nextturn.util.ClientIpUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * Abstract base controller providing cross-cutting helper methods for multi-tenant context binding,
 * header-to-parameter synchronization validation, authenticated principal resolution, and issuance or
 * revocation of the browser {@code nt_stream_session} Dashboard SSE cookie
 * (*lớp điều khiển cơ sở cung cấp các hàm dùng chung cho ngữ cảnh đa tổ chức và xác thực*).
 */
public abstract class BaseController {

    private static final Logger log = LoggerFactory.getLogger(BaseController.class);

    /**
     * Forces the {@code Secure} attribute on {@code nt_stream_session} cookies (TLS is auto-detected too).
     */
    @Value("${nextturn.sse.stream-session.cookie-secure:false}")
    private boolean cookieSecure;

    private DashboardStreamSessionService streamSessionService;
    private DashboardStreamSessionFilter streamSessionFilter;
    private DashboardStreamRateLimiter streamRateLimiter;

    @Autowired(required = false)
    public void setStreamSessionService(DashboardStreamSessionService streamSessionService) {
        this.streamSessionService = streamSessionService;
    }

    @Autowired(required = false)
    public void setStreamSessionFilter(DashboardStreamSessionFilter streamSessionFilter) {
        this.streamSessionFilter = streamSessionFilter;
    }

    @Autowired(required = false)
    public void setStreamRateLimiter(DashboardStreamRateLimiter streamRateLimiter) {
        this.streamRateLimiter = streamRateLimiter;
    }

    /**
     * Charges one token of the caller's dashboard SSE budget (10/user/min and 20/IP/min).
     * <p>
     * The limiter is optional so web-layer slice tests that do not import it keep booting; when
     * present, an exhausted bucket surfaces as {@code SYS_010} -> HTTP 429 + {@code Retry-After}.
     *
     * @param request    current HTTP request (client IP resolution), may be {@code null}
     * @param userId     resolved caller subject, may be {@code null} only when an anonymous call would be rejected anyway
     */
    protected void acquireStreamRateLimit(HttpServletRequest request, String userId) {
        if (streamRateLimiter != null) {
            streamRateLimiter.tryAcquire(userId, ClientIpUtil.resolve(request));
        }
    }

    /**
     * Issues an {@code nt_stream_session} cookie bound to the caller's identity and scope.
     * <p>
     * Authentication is normally a Bearer JWT. When a single-use bootstrap {@code streamToken} is
     * supplied (body field or {@code ?streamToken=...}) it is consumed instead, which is how a plain
     * browser can obtain the cookie after the initial bootstrap step.
     *
     * @param scope          cookie scope (tenant or platform)
     * @param currentUser    resolved caller, may be {@code null} when only a bootstrap token is given
     * @param authentication current authentication (authorities), may be {@code null}
     * @param body           optional request body carrying a bootstrap token
     * @param request        current HTTP request
     * @param response       current HTTP response
     */
    protected ResponseEntity<BaseResponse<DashboardStreamSessionResponse>> issueStreamSession(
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

        DashboardStreamTokenService.StreamScope streamScope = toTokenScope(scope);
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
            // Charge the budget to the bootstrap caller (the single-use token is bound to them), not an anonymous peer.
            acquireStreamRateLimit(request, userId);
        } else {
            if (currentUser == null && authentication == null) {
                throw new AppException(SystemErrorCode.UNAUTHORIZED);
            }
            userId = currentUser != null ? currentUser.userId() : authentication.getName();
            email = currentUser != null ? currentUser.email() : null;
            authorities = authentication != null
                    ? authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList()
                    : List.of();
            if (scope.scope() == DashboardStreamTokenService.StreamScope.TENANT_DASHBOARD) {
                tenantCode = TenantContextHolder.getTenantCode();
                if (tenantCode == null && currentUser != null) {
                    tenantCode = currentUser.tenantId();
                }
            }
            acquireStreamRateLimit(request, userId);
        }

        DashboardStreamSessionService.IssuedSession issued = streamSessionService.issueSession(
                userId, email, tenantCode, streamScope, authorities);

        scope.writeCookie(request, response, issued.sessionId(), issued.expiresInSeconds(), cookieSecure);
        LogContract.info(log, LogDomain.SECURITY, "sse_stream_session_cookie_issued")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenantCode)
                .field("scope", streamScope.name())
                .emit();

        DashboardStreamSessionResponse payload = DashboardStreamSessionResponse.builder()
                .expiresInSeconds(issued.expiresInSeconds())
                .expiresAt(LocalDateTime.ofInstant(issued.expiresAt(), ZoneId.systemDefault()))
                .scope(streamScope.name())
                .streamUrl(streamUrl(streamScope))
                .cookieName(scope.cookieName())
                .build();
        return ResponseEntity.ok(BaseResponse.ok("Đã tạo phiên kết nối SSE Dashboard", payload));
    }

    /**
     * Revokes the {@code nt_stream_session} session presented on the request and clears the cookie.
     *
     * @param scope    cookie scope (tenant or platform)
     * @param request  current HTTP request
     * @param response current HTTP response
     */
    protected ResponseEntity<BaseResponse<Void>> revokeStreamSession(
            StreamSessionCookie scope,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String sessionId = scope.readSessionId(request);
        if (sessionId != null && streamSessionService != null) {
            streamSessionService.revokeSession(sessionId);
        }
        scope.clearCookie(request, response);
        return ResponseEntity.ok(BaseResponse.ok("Đã thu hồi phiên kết nối SSE Dashboard"));
    }

    /**
     * Resolves the currently authenticated user.
     */
    protected AuthenticatedUser currentUser() {
        return SecurityContextHelper.resolveCurrentUser().orElse(null);
    }

    private static DashboardStreamTokenService.StreamScope toTokenScope(StreamSessionCookie scope) {
        return scope.scope();
    }

    private static String streamUrl(DashboardStreamTokenService.StreamScope streamScope) {
        return streamScope == DashboardStreamTokenService.StreamScope.TENANT_DASHBOARD
                ? "/api/v1/dashboard/overview/stream"
                : "/api/v1/central/dashboard/overview/stream";
    }

    /**
     * Resolves the effective tenant code from HTTP header ({@code X-Tenant-Code}) or query parameter
     * ({@code tenantCode}) and binds it to {@link TenantContextHolder}.
     *
     * @param headerTenantCode tenant code from {@code X-Tenant-Code} request header (optional)
     * @param paramTenantCode  tenant code from query or path parameter (optional)
     * @return the effective resolved tenant code, or current context tenant code if neither was provided
     */
    protected String ensureTenantContext(String headerTenantCode, String paramTenantCode) {
        String effective = (headerTenantCode != null && !headerTenantCode.isBlank())
                ? headerTenantCode.trim()
                : (paramTenantCode != null && !paramTenantCode.isBlank() ? paramTenantCode.trim() : null);

        if (effective != null && !effective.isBlank()) {
            TenantContextHolder.setTenantCode(effective);
            return effective;
        }
        return TenantContextHolder.getTenantCode();
    }

    /**
     * Convenience overload that binds tenant context from the {@code X-Tenant-Code} request header.
     *
     * @param headerTenantCode tenant code from {@code X-Tenant-Code} request header (optional)
     * @return the effective resolved tenant code
     */
    protected String ensureTenantContext(String headerTenantCode) {
        return ensureTenantContext(headerTenantCode, null);
    }

    /**
     * Validates that if an {@code X-Tenant-Code} or {@code X-Tenant-Id} header is present,
     * it matches the target tenant code requested in the payload or URL path.
     *
     * @param targetTenantCode requested tenant code in payload or path variable
     * @param servletRequest   current HTTP servlet request
     */
    protected void validateHeaderSync(String targetTenantCode, HttpServletRequest servletRequest) {
        if (servletRequest == null || targetTenantCode == null || targetTenantCode.isBlank()) {
            return;
        }
        String headerTenant = servletRequest.getHeader(TenantHeaderConstant.X_TENANT_CODE_HEADER);
        if (headerTenant == null || headerTenant.isBlank()) {
            headerTenant = servletRequest.getHeader(TenantHeaderConstant.X_TENANT_ID_HEADER);
        }
        if (headerTenant != null && !headerTenant.isBlank()) {
            String cleanHeader = headerTenant.trim();
            if (!cleanHeader.equalsIgnoreCase(targetTenantCode.trim())) {
                LogContract.warn(log, LogDomain.SECURITY, "tenant_header_mismatch")
                        .outcome(LogOutcome.REJECTED)
                        .field("headerTenant", cleanHeader)
                        .field("targetTenant", targetTenantCode.trim())
                        .emit();
                throw new AuthException(
                        AuthErrorCode.TENANT_MISMATCH,
                        "Header " + TenantHeaderConstant.X_TENANT_CODE_HEADER + " [" + cleanHeader + "] does not match requested tenantCode [" + targetTenantCode.trim() + "]"
                );
            }
        }
    }

    /**
     * Null-safe extraction of user ID from {@link AuthenticatedUser}.
     */
    protected String extractUserId(AuthenticatedUser currentUser) {
        return currentUser != null ? currentUser.userId() : null;
    }

    /**
     * Null-safe check whether the current user is a facility staff member (TENANT_ADMIN or COUNTER_STAFF).
     */
    protected boolean isStaffUser(AuthenticatedUser currentUser) {
        return currentUser != null && currentUser.isStaff();
    }
}