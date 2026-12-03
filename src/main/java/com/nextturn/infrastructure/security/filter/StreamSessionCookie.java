package com.nextturn.infrastructure.security.filter;

import com.nextturn.constant.DashboardEndpointConstant;
import com.nextturn.service.dashboard.DashboardStreamTokenService.StreamScope;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.net.URI;

/**
 * Shared protocol constants and helpers for the {@code nt_stream_session} Dashboard SSE cookie.
 * <p>
 * Any authenticated Dashboard request is always expected to satisfy the SSE controller's
 * {@code @RequireTenantAdmin} (or {@code @RequireSuperAdmin}) role rule as well.
 *
 * @param scope      stream scope the cookie is bound to
 * @param cookiePath cookie {@code Path} attribute, scoped to the API tree
 */
public record StreamSessionCookie(StreamScope scope, String cookiePath) {

    public static final String COOKIE_NAME = "nt_stream_session";
    public static final String COOKIE_PATH = "/api/v1";
    public static final String COOKIE_SAME_SITE_LAX = "Lax";
    public static final String COOKIE_SAME_SITE_NONE = "None";
    public static final String COOKIE_SAME_SITE = COOKIE_SAME_SITE_LAX;

    public static final StreamSessionCookie TENANT = new StreamSessionCookie(
            StreamScope.TENANT_DASHBOARD, COOKIE_PATH);
    public static final StreamSessionCookie PLATFORM = new StreamSessionCookie(
            StreamScope.PLATFORM_DASHBOARD, COOKIE_PATH);

    public String cookieName() {
        return COOKIE_NAME;
    }

    /**
     * Resolves the cookie binding for a URI inside one of the dashboard trees, or {@code null} otherwise.
     */
    public static StreamSessionCookie forUri(String uri) {
        if (uri == null) {
            return null;
        }
        if (uri.equals(DashboardEndpointConstant.TENANT_DASHBOARD_BASE)
                || uri.startsWith(DashboardEndpointConstant.TENANT_DASHBOARD_BASE + "/")) {
            return TENANT;
        }
        if (uri.equals(DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE)
                || uri.startsWith(DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + "/")) {
            return PLATFORM;
        }
        return null;
    }

    /**
     * Reads the raw {@code nt_stream_session} cookie value, or {@code null} when absent or blank.
     */
    public static String readSessionId(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (cookie != null && COOKIE_NAME.equals(cookie.getName())) {
                String value = cookie.getValue();
                return (value != null && !value.isBlank()) ? value.trim() : null;
            }
        }
        return null;
    }

    /**
     * Writes the session cookie. Always {@code HttpOnly}, {@code SameSite=Lax}, and scoped to the
     * dashboard path so it is never attached to unrelated API calls.
     */
    public void writeCookie(HttpServletRequest request, HttpServletResponse response, String sessionId, long maxAgeSeconds) {
        writeCookie(request, response, sessionId, maxAgeSeconds, false);
    }

    /**
     * Writes the session cookie, also marking it {@code Secure} when the configured flag forces it or the
     * request arrived over TLS ({@code X-Forwarded-Proto: https} is honoured).
     */
    public void writeCookie(
            HttpServletRequest request,
            HttpServletResponse response,
            String sessionId,
            long maxAgeSeconds,
            boolean forceSecure
    ) {
        response.addHeader("Set-Cookie", buildSetCookie(request, sessionId, maxAgeSeconds, forceSecure));
    }

    /**
     * Clears the cookie with {@code Max-Age=0} (logout / revocation).
     */
    public void clearCookie(HttpServletRequest request, HttpServletResponse response) {
        clearCookie(request, response, false);
    }

    /**
     * Clears the cookie, matching the {@code Secure} attribute used when it was issued.
     */
    public void clearCookie(HttpServletRequest request, HttpServletResponse response, boolean forceSecure) {
        response.addHeader("Set-Cookie", buildSetCookie(request, "", 0L, forceSecure));
    }

    private String buildSetCookie(HttpServletRequest request, String value, long maxAgeSeconds, boolean forceSecure) {
        boolean secure = forceSecure || isSecureRequest(request);
        boolean crossSite = isCrossSiteRequest(request);
        // SameSite=None is mandatory for genuinely cross-site browser cookies and requires Secure.
        String sameSite = (crossSite && secure) ? COOKIE_SAME_SITE_NONE : COOKIE_SAME_SITE_LAX;

        StringBuilder header = new StringBuilder(170);
        header.append(COOKIE_NAME).append('=').append(value);
        header.append("; Path=").append(cookiePath);
        header.append("; Max-Age=").append(maxAgeSeconds);
        header.append("; HttpOnly");
        header.append("; SameSite=").append(sameSite);
        if (secure) {
            header.append("; Secure");
        }
        return header.toString();
    }

    /**
     * Detects a cross-site browser request from {@code Sec-Fetch-Site: cross-site} or, for HTTPS
     * requests, from an {@code Origin} host that differs from the request host.
     */
    public static boolean isCrossSiteRequest(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String secFetchSite = request.getHeader("Sec-Fetch-Site");
        if ("cross-site".equalsIgnoreCase(secFetchSite)) {
            return true;
        }
        if (!isSecureRequest(request)) {
            return false;
        }
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return false;
        }
        String cleanOrigin = origin.trim();
        if ("null".equalsIgnoreCase(cleanOrigin)) {
            return true;
        }
        try {
            URI originUri = URI.create(cleanOrigin);
            String originHost = originUri.getHost();
            String requestHost = request.getServerName();
            if (originHost == null || requestHost == null) {
                return true;
            }
            return !originHost.equalsIgnoreCase(requestHost.trim());
        } catch (IllegalArgumentException ex) {
            return true;
        }
    }

    /**
     * Detects HTTPS directly or behind a TLS-terminating reverse proxy.
     */
    public static boolean isSecureRequest(HttpServletRequest request) {
        if (request.isSecure()) {
            return true;
        }
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        return forwardedProto != null && "https".equalsIgnoreCase(forwardedProto.trim().split(",")[0].trim());
    }
}