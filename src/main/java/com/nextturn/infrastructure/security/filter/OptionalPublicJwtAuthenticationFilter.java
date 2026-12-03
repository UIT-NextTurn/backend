package com.nextturn.infrastructure.security.filter;

import com.nextturn.infrastructure.security.keycloak.KeycloakJwtAuthenticationConverter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Applies <em>optional</em> Bearer JWT authentication to {@code /api/v1/public/**} endpoints.
 * <p>
 * Public endpoints are {@code permitAll()} and the resource-server filter deliberately resolves no
 * token there, so an invalid or placeholder token can never turn a public request into a {@code 401}.
 * This filter runs after {@code BearerTokenAuthenticationFilter} and, only for public paths, tries to
 * decode a presented Bearer token. A valid token populates the {@code SecurityContext} so
 * {@code @CurrentUser} works; an invalid/expired token is ignored and the request continues as
 * anonymous.
 */
public class OptionalPublicJwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(OptionalPublicJwtAuthenticationFilter.class);

    private static final String PUBLIC_BASE = "/api/v1/public";

    private final JwtDecoder jwtDecoder;
    private final KeycloakJwtAuthenticationConverter authenticationConverter;
    private final DefaultBearerTokenResolver bearerTokenResolver = new DefaultBearerTokenResolver();

    public OptionalPublicJwtAuthenticationFilter(
            @Nullable JwtDecoder jwtDecoder,
            @NonNull KeycloakJwtAuthenticationConverter authenticationConverter
    ) {
        this.jwtDecoder = jwtDecoder;
        this.authenticationConverter = authenticationConverter;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        if (jwtDecoder == null) {
            return true;
        }
        String uri = request.getRequestURI();
        return uri == null || !(uri.equals(PUBLIC_BASE) || uri.startsWith(PUBLIC_BASE + "/"));
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        if (!hasAuthenticatedUser()) {
            Authentication authentication = resolveOptionalAuthentication(request);
            if (authentication != null) {
                SecurityContextHolder.getContext().setAuthentication(authentication);
            }
        }
        filterChain.doFilter(request, response);
    }

    private boolean hasAuthenticatedUser() {
        Authentication existing = SecurityContextHolder.getContext().getAuthentication();
        return existing != null
                && existing.isAuthenticated()
                && !(existing instanceof AnonymousAuthenticationToken);
    }

    @Nullable
    private Authentication resolveOptionalAuthentication(HttpServletRequest request) {
        try {
            String token = bearerTokenResolver.resolve(request);
            if (token == null || token.isBlank()) {
                return null;
            }
            Jwt jwt = jwtDecoder.decode(token);
            if (jwt != null) {
                log.debug("Authenticated optional Bearer token on public endpoint {} for subject {}",
                        request.getRequestURI(), jwt.getSubject());
                return authenticationConverter.convert(jwt);
            }
            return null;
        } catch (JwtException | AuthenticationException ex) {
            log.debug("Ignoring invalid Bearer token on public endpoint {}: {}", request.getRequestURI(), ex.getMessage());
            return null;
        }
    }
}
