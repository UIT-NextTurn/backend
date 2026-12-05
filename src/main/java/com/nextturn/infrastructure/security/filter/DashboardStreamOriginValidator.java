package com.nextturn.infrastructure.security.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.dto.BaseResponse;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.List;

/**
 * Origin and {@code Sec-Fetch-Site} guard for browser (cookie or bootstrap-token authenticated) Dashboard
 * SSE handshakes. Such requests cannot send an {@code Authorization} header, so the standard CORS
 * mechanism alone is not enough: a malicious page must not be able to mint or use a session cookie.
 * <p>
 * Requests carrying a Bearer JWT are exempt: they are not CSRF-able by browsers and must keep working
 * for non-browser clients.
 * <p>
 * Runs as the very first filter in the security chain (before {@code CorsFilter}) so rejections are
 * returned as a standard {@link BaseResponse} JSON envelope instead of {@code CorsFilter}'s bare 403.
 */
@Component
public class DashboardStreamOriginValidator extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DashboardStreamOriginValidator.class);
    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();
    private static final String SEC_FETCH_SITE = "Sec-Fetch-Site";

    private final List<String> allowedOriginPatterns;
    private final ObjectMapper objectMapper;

    @Autowired
    public DashboardStreamOriginValidator(
            @Value("${cors.allowed-origin-patterns:http://localhost:3000,http://localhost:5173,http://127.0.0.1:3000,http://127.0.0.1:5173}")
            List<String> allowedOriginPatterns,
            @Autowired(required = false) ObjectMapper objectMapper
    ) {
        this.allowedOriginPatterns = allowedOriginPatterns == null
                ? List.of()
                : allowedOriginPatterns.stream().map(String::trim).filter(pattern -> !pattern.isEmpty()).toList();
        this.objectMapper = objectMapper != null ? objectMapper : StreamFilterSupport.defaultObjectMapper();
    }

    /**
     * Test/DI-friendly constructor defaulting to a standalone {@link ObjectMapper}.
     */
    public DashboardStreamOriginValidator(List<String> allowedOriginPatterns) {
        this(allowedOriginPatterns, null);
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        if (!isGuardedRequest(request) || StreamFilterSupport.hasBearerHeader(request)) {
            filterChain.doFilter(request, response);
            return;
        }
        Rejection rejection = check(request);
        if (rejection != null) {
            logRejection(request, rejection);
            writeError(response, rejection);
            return;
        }
        filterChain.doFilter(request, response);
    }

    /**
     * Evaluates the browser-origin policy for the request.
     *
     * @return {@code null} when acceptable, otherwise the rejection
     */
    public Rejection check(HttpServletRequest request) {
        // An explicitly allowlisted Origin wins even when the browser reports Sec-Fetch-Site:
        // cross-site. This covers the deployed frontend being served from a different origin
        // (for example http://localhost:3000 while the API lives on nextturn-dev:8080).
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && !origin.isBlank()) {
            return isAllowedOrigin(origin.trim()) ? null : Rejection.originNotAllowed(origin.trim());
        }

        String secFetchSite = request.getHeader(SEC_FETCH_SITE);
        if ("cross-site".equalsIgnoreCase(secFetchSite)) {
            return Rejection.crossSite();
        }

        // No Origin: only same-origin/same-site browser requests are trustworthy. Non-browser
        // Bearer callers are exempted earlier; credential-less stream reads fall through to 401.
        if (!requiresBrowserOriginCheck(request)) {
            return null;
        }
        if ("same-origin".equalsIgnoreCase(secFetchSite) || "same-site".equalsIgnoreCase(secFetchSite)) {
            return null;
        }
        return Rejection.missingOrigin();
    }

    /**
     * Exchange requests always require an origin signal; stream reads only when a browser credential
     * (the session cookie or a bootstrap token) is actually present.
     */
    private boolean requiresBrowserOriginCheck(HttpServletRequest request) {
        if (HttpMethod.POST.matches(request.getMethod()) || HttpMethod.DELETE.matches(request.getMethod())) {
            return true;
        }
        if (!HttpMethod.GET.matches(request.getMethod())) {
            return false;
        }
        return hasSessionCookie(request) || hasBootstrapToken(request);
    }

    private static boolean hasSessionCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (cookie != null && StreamSessionCookie.COOKIE_NAME.equals(cookie.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBootstrapToken(HttpServletRequest request) {
        String token = request.getParameter(DashboardStreamTokenFilter.STREAM_TOKEN_PARAM);
        return token != null && !token.isBlank();
    }

    /**
     * True for the two SSE stream reads and the two session-minting/revocation endpoints.
     */
    public boolean isGuardedRequest(HttpServletRequest request) {
        String uri = UrlPathHelper.defaultInstance.getRequestUri(request);
        String method = request.getMethod();
        if (HttpMethod.GET.matches(method)) {
            return StreamFilterSupport.TENANT_STREAM_URI.equals(uri)
                    || StreamFilterSupport.PLATFORM_STREAM_URI.equals(uri);
        }
        if (HttpMethod.POST.matches(method) || HttpMethod.DELETE.matches(method)) {
            return StreamFilterSupport.TENANT_SESSION_URI.equals(uri)
                    || StreamFilterSupport.PLATFORM_SESSION_URI.equals(uri);
        }
        return false;
    }

    private boolean isAllowedOrigin(String origin) {
        return allowedOriginPatterns.stream().anyMatch(pattern -> PATH_MATCHER.match(pattern, origin));
    }

    private void logRejection(HttpServletRequest request, Rejection rejection) {
        LogContract.warn(log, LogDomain.SECURITY, "sse_stream_origin_rejected")
                .outcome(LogOutcome.REJECTED)
                .field("uri", UrlPathHelper.defaultInstance.getRequestUri(request))
                .field("reason", rejection.message())
                .emit();
    }

    private void writeError(HttpServletResponse response, Rejection rejection) throws IOException {
        String message = rejection.status() == HttpStatus.FORBIDDEN
                ? "Access denied: cross-site request rejected"
                : rejection.message();
        StreamFilterSupport.writeJsonError(
                response,
                objectMapper,
                rejection.status(),
                message,
                SystemErrorCode.FORBIDDEN.code()
        );
    }

    /**
     * Exposes the parsed pattern list for diagnostics and tests.
     */
    public List<String> allowedOriginPatterns() {
        return allowedOriginPatterns;
    }

    /**
     * Origin guard verdict.
     *
     * @param status  HTTP status to return
     * @param message machine-readable rejection reason (safe to log)
     */
    public record Rejection(HttpStatus status, String message) {

        static Rejection crossSite() {
            return new Rejection(HttpStatus.FORBIDDEN, "cross-site");
        }

        static Rejection originNotAllowed(String origin) {
            return new Rejection(HttpStatus.FORBIDDEN, "origin-not-allowed:" + origin);
        }

        static Rejection missingOrigin() {
            return new Rejection(HttpStatus.FORBIDDEN, "missing-origin");
        }
    }
}