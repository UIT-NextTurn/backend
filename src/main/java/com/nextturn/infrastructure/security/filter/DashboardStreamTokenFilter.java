package com.nextturn.infrastructure.security.filter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.constant.DashboardEndpointConstant;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Security filter authenticating browser {@code EventSource} handshakes to Dashboard SSE streams
 * via a short-lived, single-use {@code ?streamToken=...} query parameter when no {@code Authorization}
 * header is present.
 * <p>
 * Populates a scoped {@link JwtAuthenticationToken} so downstream {@code TenantContextFilter},
 * {@code @RequireTenantAdmin}, {@code @RequireSuperAdmin}, and {@code SecurityContextHelper}
 * operate identically to standard Bearer JWT requests.
 */
@Component
public class DashboardStreamTokenFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DashboardStreamTokenFilter.class);

    public static final String STREAM_TOKEN_PARAM = "streamToken";

    /** Upper bound for the optional {@code stream-session} JSON body we are willing to buffer. */
    private static final int MAX_SESSION_BODY_BYTES = 4096;

    private final DashboardStreamTokenService streamTokenService;
    private final ObjectMapper objectMapper;

    @Autowired
    public DashboardStreamTokenFilter(
            @Autowired(required = false) DashboardStreamTokenService streamTokenService,
            @Autowired(required = false) ObjectMapper objectMapper
    ) {
        this.streamTokenService = streamTokenService;
        this.objectMapper = objectMapper != null ? objectMapper : StreamFilterSupport.defaultObjectMapper();
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        HttpServletRequest effectiveRequest = request;

        if (streamTokenService != null && isEligibleRequest(request)) {
            StreamScope expectedScope = resolveExpectedScope(request);
            String rawToken = request.getParameter(STREAM_TOKEN_PARAM);

            // Browser bootstrap calls may send the single-use token in a JSON body instead of the
            // query string. Buffer that body so the controller can still deserialize it afterwards.
            if (expectedScope != null
                    && (rawToken == null || rawToken.isBlank())
                    && isJsonSessionPost(request)) {
                BodyToken bodyToken = readBodyToken(request);
                if (bodyToken != null) {
                    effectiveRequest = bodyToken.request();
                    rawToken = bodyToken.token();
                }
            }

            if (expectedScope != null && rawToken != null && !rawToken.isBlank()) {
                Optional<ConsumedStreamPrincipal> consumedOpt = streamTokenService.consumeToken(
                        rawToken, expectedScope, request.getHeader("Origin"));
                if (consumedOpt.isPresent()) {
                    ConsumedStreamPrincipal principal = consumedOpt.get();
                    JwtAuthenticationToken authentication = buildAuthentication(principal);
                    SecurityContextHolder.getContext().setAuthentication(authentication);

                    LogContract.debug(log, LogDomain.SECURITY, "sse_stream_token_authenticated")
                            .outcome(LogOutcome.SUCCESS)
                            .tenant(principal.tenantCode())
                            .field("scope", expectedScope.name())
                            .emit();
                } else {
                    LogContract.warn(log, LogDomain.SECURITY, "sse_stream_token_rejected")
                            .outcome(LogOutcome.REJECTED)
                            .field("uri", request.getRequestURI())
                            .field("scope", expectedScope.name())
                            .emit();
                }
            }
        }

        filterChain.doFilter(effectiveRequest, response);
    }

    /**
     * True only for the two session-minting POST routes with a JSON content type. GET stream
     * handshakes keep using the query parameter so EventSource compatibility is preserved.
     */
    private boolean isJsonSessionPost(HttpServletRequest request) {
        if (!HttpMethod.POST.matches(request.getMethod())) {
            return false;
        }
        String uri = UrlPathHelper.defaultInstance.getRequestUri(request);
        if (!StreamFilterSupport.TENANT_SESSION_URI.equals(uri)
                && !StreamFilterSupport.PLATFORM_SESSION_URI.equals(uri)) {
            return false;
        }
        String contentType = request.getContentType();
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        try {
            return MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException ex) {
            return false;
        }
    }

    /**
     * Reads the JSON body once, extracts an optional {@code streamToken}, and returns a wrapper that
     * replays the exact bytes to the controller.
     */
    private BodyToken readBodyToken(HttpServletRequest request) {
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_SESSION_BODY_BYTES + 1);
            if (body.length > MAX_SESSION_BODY_BYTES) {
                return null;
            }
            return new BodyToken(new CachedBodyHttpServletRequest(request, body), extractStreamToken(body));
        } catch (IOException ex) {
            LogContract.warn(log, LogDomain.SECURITY, "sse_stream_token_body_read")
                    .outcome(LogOutcome.FAILED)
                    .field("uri", request.getRequestURI())
                    .emit();
            return null;
        }
    }

    private String extractStreamToken(byte[] body) {
        if (body.length == 0) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode tokenNode = root != null ? root.get(STREAM_TOKEN_PARAM) : null;
            return tokenNode != null && tokenNode.isTextual() ? tokenNode.asText() : null;
        } catch (IOException ex) {
            return null;
        }
    }

    private record BodyToken(HttpServletRequest request, String token) {
    }

    private boolean isEligibleRequest(HttpServletRequest request) {
        if (!HttpMethod.GET.matches(request.getMethod()) && !HttpMethod.POST.matches(request.getMethod())) {
            return false;
        }
        if (StreamFilterSupport.hasBearerHeader(request)) {
            return false;
        }
        Authentication existing = SecurityContextHolder.getContext().getAuthentication();
        return existing == null || !existing.isAuthenticated();
    }

    private StreamScope resolveExpectedScope(HttpServletRequest request) {
        String uri = UrlPathHelper.defaultInstance.getRequestUri(request);
        String method = request.getMethod();
        if (HttpMethod.GET.matches(method)) {
            if (StreamFilterSupport.TENANT_STREAM_URI.equals(uri)) {
                return StreamScope.TENANT_DASHBOARD;
            }
            if (StreamFilterSupport.PLATFORM_STREAM_URI.equals(uri)) {
                return StreamScope.PLATFORM_DASHBOARD;
            }
            return null;
        }
        if (HttpMethod.POST.matches(method)) {
            if (StreamFilterSupport.TENANT_SESSION_URI.equals(uri)) {
                return StreamScope.TENANT_DASHBOARD;
            }
            if (StreamFilterSupport.PLATFORM_SESSION_URI.equals(uri)) {
                return StreamScope.PLATFORM_DASHBOARD;
            }
        }
        return null;
    }

    private JwtAuthenticationToken buildAuthentication(ConsumedStreamPrincipal principal) {
        Instant now = Instant.now();
        String subject = (principal.userId() != null && !principal.userId().isBlank())
                ? principal.userId()
                : "sse-user";
        Jwt.Builder jwtBuilder = Jwt.withTokenValue("sse-stream-token")
                .header("alg", "none")
                .subject(subject)
                .claim("stream_scope", principal.scope().name())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(30));

        if (principal.email() != null && !principal.email().isBlank()) {
            jwtBuilder.claim("email", principal.email());
        }
        if (principal.tenantCode() != null && !principal.tenantCode().isBlank()) {
            jwtBuilder.claim("tenant_code", principal.tenantCode());
        }

        List<SimpleGrantedAuthority> authorities = principal.authorities().stream()
                .map(SimpleGrantedAuthority::new)
                .toList();

        return new JwtAuthenticationToken(jwtBuilder.build(), authorities, subject);
    }
}
