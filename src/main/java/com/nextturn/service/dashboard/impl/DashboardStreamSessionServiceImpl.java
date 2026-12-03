package com.nextturn.service.dashboard.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.constant.ValkeyKeyConstant;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import com.nextturn.service.dashboard.DashboardStreamTokenService.StreamScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Default implementation of {@link DashboardStreamSessionService} backed by Valkey with a bounded
 * in-memory fallback for environments where Valkey is unavailable.
 * <p>
 * Each browser Dashboard stream session is an opaque 256-bit identifier (never a JWT) stored with a
 * bounded TTL and strictly bound to {@code (userId, email, tenantCode, scope, authorities)}.
 */
@Service
public class DashboardStreamSessionServiceImpl implements DashboardStreamSessionService {

    private static final Logger log = LoggerFactory.getLogger(DashboardStreamSessionServiceImpl.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int SESSION_BYTE_LENGTH = 32;
    private static final long MIN_TTL_SECONDS = 60L;
    private static final long MAX_TTL_SECONDS = 86_400L;
    private static final long REVOCATION_TTL_SECONDS = 86_400L;
    private static final int MAX_FALLBACK_ENTRIES = 10_000;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final long ttlSeconds;

    private final ConcurrentHashMap<String, StoredStreamSession> fallbackStore = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> fallbackRevokedSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> fallbackRevokedUsers = new ConcurrentHashMap<>();

    @Autowired
    public DashboardStreamSessionServiceImpl(
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Value("${nextturn.sse.stream-session.ttl-seconds:28800}") long configuredTtlSeconds
    ) {
        this(redisTemplate, objectMapper, Clock.systemDefaultZone(), configuredTtlSeconds);
    }

    public DashboardStreamSessionServiceImpl(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            long configuredTtlSeconds
    ) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
        this.ttlSeconds = Math.max(MIN_TTL_SECONDS, Math.min(MAX_TTL_SECONDS, configuredTtlSeconds));
    }

    @Override
    public IssuedSession issueSession(
            String userId,
            String email,
            String tenantCode,
            StreamScope scope,
            List<String> authorities
    ) {
        if (scope == null) {
            throw new IllegalArgumentException("StreamScope must not be null");
        }

        byte[] randomBytes = new byte[SESSION_BYTE_LENGTH];
        SECURE_RANDOM.nextBytes(randomBytes);
        String sessionId = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);

        String cleanUserId = (userId != null && !userId.isBlank()) ? userId.trim() : "sse-user";
        String cleanEmail = (email != null && !email.isBlank()) ? email.trim() : null;
        String cleanTenant = (scope == StreamScope.TENANT_DASHBOARD && tenantCode != null && !tenantCode.isBlank())
                ? tenantCode.trim().toLowerCase()
                : null;
        List<String> authorityNames = authorities == null
                ? List.of()
                : authorities.stream()
                        .filter(authority -> authority != null && !authority.isBlank())
                        .distinct()
                        .toList();

        Instant now = Instant.now(clock);
        Instant expiresAt = now.plusSeconds(ttlSeconds);
        StoredStreamSession stored = new StoredStreamSession(
                cleanUserId,
                cleanEmail,
                cleanTenant,
                scope,
                authorityNames,
                expiresAt.toEpochMilli()
        );
        storeSession(sessionId, stored);

        LogContract.debug(log, LogDomain.SECURITY, "sse_stream_session_issued")
                .outcome(LogOutcome.SUCCESS)
                .tenant(cleanTenant)
                .field("scope", scope.name())
                .emit();

        return new IssuedSession(sessionId, ttlSeconds, expiresAt);
    }

    @Override
    public Optional<ConsumedStreamSession> resolveSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String cleanSessionId = sessionId.trim();
        if (isSessionRevoked(cleanSessionId)) {
            return Optional.empty();
        }
        StoredStreamSession stored = fetchSession(cleanSessionId);
        if (stored == null) {
            return Optional.empty();
        }
        if (Instant.now(clock).toEpochMilli() >= stored.expiresAtEpochMilli()) {
            deleteSession(cleanSessionId);
            return Optional.empty();
        }
        if (stored.userId() != null && isUserRevoked(stored.userId())) {
            return Optional.empty();
        }
        return Optional.of(toConsumedSession(cleanSessionId, stored));
    }

    private static ConsumedStreamSession toConsumedSession(String sessionId, StoredStreamSession stored) {
        return new ConsumedStreamSession(
                sessionId,
                stored.userId(),
                stored.email(),
                stored.tenantCode(),
                stored.scope(),
                stored.authorities() != null ? stored.authorities() : List.of()
        );
    }

    @Override
    public Optional<ConsumedStreamSession> inspectSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        StoredStreamSession stored = fetchSession(sessionId.trim());
        return stored == null ? Optional.empty() : Optional.of(toConsumedSession(sessionId.trim(), stored));
    }

    @Override
    public void revokeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String cleanSessionId = sessionId.trim();
        deleteSession(cleanSessionId);
        markRevokedSessions(cleanSessionId);
        LogContract.info(log, LogDomain.SECURITY, "sse_stream_session_revoked")
                .outcome(LogOutcome.SUCCESS)
                .emit();
    }

    @Override
    public void revokeAllForUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String cleanUserId = userId.trim();
        markRevokedUser(cleanUserId);
        LogContract.info(log, LogDomain.SECURITY, "sse_stream_user_revoked")
                .outcome(LogOutcome.SUCCESS)
                .emit();
    }

    @Override
    public boolean isSessionRevoked(String sessionId, String userId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        return isSessionRevoked(sessionId.trim()) || (userId != null && !userId.isBlank() && isUserRevoked(userId));
    }

    @Override
    public boolean isSessionRevokedOrMissing(String sessionId, String userId) {
        if (sessionId == null || sessionId.isBlank()) {
            return true;
        }
        if (isSessionRevoked(sessionId.trim())) {
            return true;
        }
        if (userId != null && !userId.isBlank() && isUserRevoked(userId)) {
            return true;
        }
        return resolveSession(sessionId).isEmpty();
    }

    // -------------------------------------------------------------------------
    // Valkey-backed store with bounded in-memory fallback
    // -------------------------------------------------------------------------

    private void storeSession(String sessionId, StoredStreamSession stored) {
        if (redisTemplate != null) {
            try {
                String json = objectMapper.writeValueAsString(stored);
                redisTemplate.opsForValue().set(
                        ValkeyKeyConstant.sseStreamSessionKey(sessionId),
                        json,
                        Duration.ofSeconds(ttlSeconds)
                );
                return;
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SECURITY, "sse_stream_session_store_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .emit();
            }
        }
        pruneExpiredFallbackSessions();
        if (fallbackStore.size() < MAX_FALLBACK_ENTRIES) {
            fallbackStore.put(sessionId, stored);
        }
    }

    private StoredStreamSession fetchSession(String sessionId) {
        if (redisTemplate != null) {
            try {
                String json = redisTemplate.opsForValue().get(ValkeyKeyConstant.sseStreamSessionKey(sessionId));
                if (json != null && !json.isBlank()) {
                    return objectMapper.readValue(json, StoredStreamSession.class);
                }
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SECURITY, "sse_stream_session_read_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .emit();
            }
        }
        return fallbackStore.get(sessionId);
    }

    private void deleteSession(String sessionId) {
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(ValkeyKeyConstant.sseStreamSessionKey(sessionId));
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SECURITY, "sse_stream_session_delete_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .emit();
            }
        }
        fallbackStore.remove(sessionId);
    }

    private boolean isSessionRevoked(String sessionId) {
        if (redisTemplate != null) {
            try {
                if (Boolean.TRUE.equals(redisTemplate.hasKey(ValkeyKeyConstant.sseStreamSessionKey(revocationKey(sessionId))))) {
                    return true;
                }
            } catch (Exception ex) {
                logRevocationLookupFallback("sse_stream_session_revocation_read_fallback", ex);
            }
        }
        return fallbackRevokedSessions.getOrDefault(sessionId, 0L) > Instant.now(clock).toEpochMilli();
    }

    private boolean isUserRevoked(String userId) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        String cleanUserId = userId.trim();
        if (redisTemplate != null) {
            try {
                if (Boolean.TRUE.equals(redisTemplate.hasKey(ValkeyKeyConstant.sseRevokedUserKey(cleanUserId)))) {
                    return true;
                }
            } catch (Exception ex) {
                logRevocationLookupFallback("sse_stream_user_revocation_read_fallback", ex);
            }
        }
        return fallbackRevokedUsers.getOrDefault(cleanUserId, 0L) > Instant.now(clock).toEpochMilli();
    }

    private void markRevokedSessions(String sessionId) {
        long expiresAtMillis = Instant.now(clock).plusSeconds(REVOCATION_TTL_SECONDS).toEpochMilli();
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(
                        ValkeyKeyConstant.sseStreamSessionKey(revocationKey(sessionId)),
                        "1",
                        Duration.ofSeconds(REVOCATION_TTL_SECONDS)
                );
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SECURITY, "sse_stream_session_revocation_store_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .emit();
            }
        }
        fallbackRevokedSessions.put(sessionId, expiresAtMillis);
    }

    private void markRevokedUser(String userId) {
        long expiresAtMillis = Instant.now(clock).plusSeconds(REVOCATION_TTL_SECONDS).toEpochMilli();
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(
                        ValkeyKeyConstant.sseRevokedUserKey(userId),
                        "1",
                        Duration.ofSeconds(REVOCATION_TTL_SECONDS)
                );
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SECURITY, "sse_stream_user_revocation_store_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .emit();
            }
        }
        fallbackRevokedUsers.put(userId, expiresAtMillis);
    }

    private void pruneExpiredFallbackSessions() {
        long nowMillis = Instant.now(clock).toEpochMilli();
        fallbackStore.entrySet().removeIf(entry -> entry.getValue().expiresAtEpochMilli() < nowMillis);
        fallbackRevokedSessions.entrySet().removeIf(entry -> entry.getValue() < nowMillis);
        fallbackRevokedUsers.entrySet().removeIf(entry -> entry.getValue() < nowMillis);
    }

    private void logRevocationLookupFallback(String event, Exception ex) {
        LogContract.warn(log, LogDomain.SECURITY, event)
                .outcome(LogOutcome.DEGRADED)
                .cause(ex)
                .emit();
    }

    /**
     * Revocation markers live under the session prefix so a single namespace holds both the live
     * session and its tombstone; the tombstone is distinguished by a fixed suffix.
     */
    private static String revocationKey(String sessionId) {
        return sessionId + ":revoked";
    }

    private record StoredStreamSession(
            String userId,
            String email,
            String tenantCode,
            StreamScope scope,
            List<String> authorities,
            long expiresAtEpochMilli
    ) {
    }
}