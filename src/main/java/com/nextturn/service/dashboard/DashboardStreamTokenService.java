package com.nextturn.service.dashboard;

import com.nextturn.dto.dashboard.DashboardStreamTokenResponse;
import com.nextturn.infrastructure.security.principal.AuthenticatedUser;
import org.springframework.security.core.GrantedAuthority;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Contract for minting and atomically consuming short-lived, single-use opaque tokens bound to
 * {@code (userId, tenantCode, streamScope)} so browser {@code EventSource} clients can open
 * authenticated Dashboard SSE streams without sending an {@code Authorization} header.
 */
public interface DashboardStreamTokenService {

    enum StreamScope {
        TENANT_DASHBOARD,
        PLATFORM_DASHBOARD
    }

    record ConsumedStreamPrincipal(
            String userId,
            String email,
            String tenantCode,
            StreamScope scope,
            List<String> authorities
    ) {
    }

    /**
     * Issues a short-lived single-use stream token bound to the caller's identity, tenant, role authorities, and scope.
     */
    default DashboardStreamTokenResponse issueToken(
            AuthenticatedUser caller,
            Collection<? extends GrantedAuthority> authorities,
            StreamScope scope,
            String tenantCode
    ) {
        return issueToken(caller, authorities, scope, tenantCode, null);
    }

    /**
     * Issues a short-lived single-use stream token additionally bound to the browser {@code Origin}.
     *
     * @param origin normalized request {@code Origin} header, or {@code null} when absent
     */
    DashboardStreamTokenResponse issueToken(
            AuthenticatedUser caller,
            Collection<? extends GrantedAuthority> authorities,
            StreamScope scope,
            String tenantCode,
            String origin
    );

    /**
     * Atomically consumes and validates a single-use stream token for the expected stream scope.
     * Returns empty if the token is missing, unknown, expired, already used, or bound to a different scope.
     */
    default Optional<ConsumedStreamPrincipal> consumeToken(String rawToken, StreamScope expectedScope) {
        return consumeToken(rawToken, expectedScope, null);
    }

    /**
     * Atomically consumes and validates a single-use stream token for the expected stream scope and
     * request {@code Origin}. When the token was minted with an origin binding, a missing or different
     * exchange origin is rejected.
     */
    Optional<ConsumedStreamPrincipal> consumeToken(String rawToken, StreamScope expectedScope, String requestOrigin);
}
