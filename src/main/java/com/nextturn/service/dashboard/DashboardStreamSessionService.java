package com.nextturn.service.dashboard;

import com.nextturn.service.dashboard.DashboardStreamTokenService.StreamScope;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Contract for issuing, resolving, and revoking long-lived opaque {@code nt_stream_session} identifiers
 * that authenticate browser {@code EventSource} connections to Dashboard SSE streams through an
 * {@code HttpOnly} cookie instead of an {@code Authorization} header.
 * <p>
 * Sessions are bound to {@code (userId, email, tenantCode, scope, authorities)} and remain valid until
 * their TTL elapses or they are explicitly revoked.
 */
public interface DashboardStreamSessionService {

    /**
     * Session identifier issued to the caller.
     *
     * @param sessionId        opaque 256-bit identifier (never logged)
     * @param expiresInSeconds session lifetime in seconds
     * @param expiresAt        absolute expiry instant
     */
    record IssuedSession(String sessionId, long expiresInSeconds, Instant expiresAt) {
    }

    /**
     * Stored principal resolved from a valid session identifier.
     *
     * @param sessionId   opaque session identifier (for revocation checks, never logged)
     * @param userId      bound user subject
     * @param email       bound user email (may be {@code null})
     * @param tenantCode  bound tenant code (may be {@code null} for platform scope)
     * @param scope       bound stream scope
     * @param authorities bound Spring Security authority names (e.g. {@code ROLE_TENANT_ADMIN})
     */
    record ConsumedStreamSession(
            String sessionId,
            String userId,
            String email,
            String tenantCode,
            StreamScope scope,
            List<String> authorities
    ) {
    }

    /**
     * Issues a new opaque session bound to the supplied identity, tenant, scope, and authorities.
     */
    IssuedSession issueSession(
            String userId,
            String email,
            String tenantCode,
            StreamScope scope,
            List<String> authorities
    );

    /**
     * Resolves an active session, returning empty when the identifier is unknown, expired, or revoked.
     */
    Optional<ConsumedStreamSession> resolveSession(String sessionId);

    /**
     * Looks up the stored session snapshot regardless of expiry or revocation, so callers can still
     * attribute a rejected identifier to its bound user (e.g. when reporting {@code SESSION_REVOKED}).
     */
    Optional<ConsumedStreamSession> inspectSession(String sessionId);

    /**
     * Revokes a single session so it can no longer authenticate new connections.
     */
    void revokeSession(String sessionId);

    /**
     * Revokes every session bound to a user (e.g. logout or account suspension).
     */
    void revokeAllForUser(String userId);

    /**
     * Reports whether a session has been explicitly tombstoned (individually) or its bound user has been
     * revoked. An unknown or merely expired identifier is <em>not</em> considered revoked.
     */
    boolean isSessionRevoked(String sessionId, String userId);

    /**
     * Reports whether a session can no longer keep an already-open stream alive because it has passed its
     * 30-minute idle timeout or 10-hour absolute lifetime (or its stored record is gone). Unlike
     * {@link #isSessionRevoked(String, String)} this covers passive expiry, not explicit revocation.
     */
    boolean isSessionExpired(String sessionId);
}