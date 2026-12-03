package com.nextturn.infrastructure.security.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nextturn.constant.DashboardEndpointConstant;
import com.nextturn.dto.BaseResponse;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
    private static final String TENANT_STREAM_URI =
            DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM;
    private static final String PLATFORM_STREAM_URI =
            DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM;
    private static final String TENANT_SESSION_URI =
            DashboardEndpointConstant.TENANT_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION;
    private static final String PLATFORM_SESSION_URI =
            DashboardEndpointConstant.CENTRAL_DASHBOARD_BASE + DashboardEndpointConstant.OVERVIEW_STREAM_SESSION;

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
        this.objectMapper = objectMapper != null ? objectMapper : defaultObjectMapper();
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
        if (!isGuardedRequest(request) || hasBearerHeader(request)) {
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
        String secFetchSite = request.getHeader(SEC_FETCH_SITE);
        if ("cross-site".equalsIgnoreCase(secFetchSite)) {
            return Rejection.crossSite();
        }

        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && !origin.isBlank() && !isAllowedOrigin(origin.trim())) {
            return Rejection.originNotAllowed(origin.trim());
        }
        return null;
    }

    /**
     * True for the two SSE stream reads and the two session-minting endpoints.
     */
    public boolean isGuardedRequest(HttpServletRequest request) {
        String uri = UrlPathHelper.defaultInstance.getRequestUri(request);
        String method = request.getMethod();
        if (HttpMethod.GET.matches(method)) {
            return TENANT_STREAM_URI.equals(uri) || PLATFORM_STREAM_URI.equals(uri);
        }
        if (HttpMethod.POST.matches(method)) {
            return TENANT_SESSION_URI.equals(uri) || PLATFORM_SESSION_URI.equals(uri);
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
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(rejection.status().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        BaseResponse<Object> body = BaseResponse.error(
                rejection.status().value(),
                rejection.status() == HttpStatus.FORBIDDEN ? "Access denied: cross-site request rejected" : rejection.message(),
                SystemErrorCode.FORBIDDEN.code()
        );
        objectMapper.writeValue(response.getWriter(), body);
    }

    private boolean hasBearerHeader(HttpServletRequest request) {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        return authHeader != null && !authHeader.isBlank();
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
    }

    private static ObjectMapper defaultObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }
}