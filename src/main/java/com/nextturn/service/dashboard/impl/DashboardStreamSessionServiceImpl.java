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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
 * Each browser Dashboard stream session is an opaque 256-bit identifier (never a JWT) transmitted only
 * inside the {@code HttpOnly} cookie. The server never persists the raw identifier: it stores a
 * SHA-256 hash of it as the Valkey key and in the in-memory index. Sessions are bounded by a
 * 10-hour absolute lifetime and a 30-minute idle timeout that is refreshed whenever a stream
 * connection is accepted, and remain strictly bound to
 * {@code (userId, email, tenantCode, scope, authorities)}.
 */
@Service
public class DashboardStreamSessionServiceImpl implements DashboardStreamSessionService {

    private static final Logger log = LoggerFactory.getLogger(DashboardStreamSessionServiceImpl.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int SESSION_BYTE_LENGTH = 32;
    private static final long MIN_TTL_SECONDS = 60L;
    private static final long MAX_TTL_SECONDS = 86_400L;
    private static final long DEFAULT_IDLE_TIMEOUT_SECONDS = 1_800L;
    private static final long REVOCATION_TTL_SECONDS = 86_400L;
    private static final int MAX_FALLBACK_ENTRIES = 10_000;
    private static final String HASH_ALGORITHM = "SHA-256";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final long ttlSeconds;
    private final long idleTimeoutSeconds;

    private final ConcurrentHashMap<String, StoredStreamSession> fallbackStore = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> fallbackRevokedSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> fallbackRevokedUsers = new ConcurrentHashMap<>();

    @Autowired
    public DashboardStreamSessionServiceImpl(
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Value("${nextturn.sse.stream-session.ttl-seconds:36000}") long configuredTtlSeconds,
            @Value("${nextturn.sse.stream-session.idle-timeout-seconds:1800}") long configuredIdleTimeoutSeconds
    ) {
        this(redisTemplate, objectMapper, Clock.systemDefaultZone(), configuredTtlSeconds, configuredIdleTimeoutSeconds);
    }

    /**
     * Backwards-compatible constructor defaulting the idle timeout to 30 minutes.
     */
    public DashboardStreamSessionServiceImpl(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            long configuredTtlSeconds
    ) {
        this(redisTemplate, objectMapper, clock, configuredTtlSeconds, DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    public DashboardStreamSessionServiceImpl(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            long configuredTtlSeconds,
            long configuredIdleTimeoutSeconds
    ) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
        this.ttlSeconds = Math.max(MIN_TTL_SECONDS, Math.min(MAX_TTL_SECONDS, configuredTtlSeconds));
        long idle = configuredIdleTimeoutSeconds > 0 ? configuredIdleTimeoutSeconds : DEFAULT_IDLE_TIMEOUT_SECONDS;
        this.idleTimeoutSeconds = Math.max(MIN_TTL_SECONDS, Math.min(ttlSeconds, idle));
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
        long absoluteExpiresAt = now.plusSeconds(ttlSeconds).toEpochMilli();
        long idleExpiresAt = Math.min(now.plusSeconds(idleTimeoutSeconds).toEpochMilli(), absoluteExpiresAt);
        StoredStreamSession stored = new StoredStreamSession(
                cleanUserId,
                cleanEmail,
                cleanTenant,
                scope,
                authorityNames,
                now.toEpochMilli(),
                idleExpiresAt,
                absoluteExpiresAt
        );
        storeSession(hashSessionId(sessionId), stored, secondsUntil(idleExpiresAt, now));

        LogContract.debug(log, LogDomain.SECURITY, "sse_stream_session_issued")
                .outcome(LogOutcome.SUCCESS)
                .tenant(cleanTenant)
                .field("scope", scope.name())
                .emit();

        return new IssuedSession(sessionId, ttlSeconds, Instant.ofEpochMilli(absoluteExpiresAt));
    }

    @Override
    public Optional<ConsumedStreamSession> resolveSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String cleanSessionId = sessionId.trim();
        String sessionKey = hashSessionId(cleanSessionId);
        if (hasSessionTombstone(sessionKey)) {
            return Optional.empty();
        }
        StoredStreamSession stored = fetchSession(sessionKey);
        if (stored == null) {
            return Optional.empty();
        }
        Instant now = Instant.now(clock);
        long nowMillis = now.toEpochMilli();
        if (nowMillis >= stored.absoluteExpiresAtEpochMilli() || nowMillis >= stored.idleExpiresAtEpochMilli()) {
            deleteSession(sessionKey);
            return Optional.empty();
        }
        if (stored.userId() != null && isUserRevoked(stored.userId())) {
            return Optional.empty();
        }

        // A successful stream handshake refreshes the idle timeout (clamped to the absolute lifetime).
        long refreshedIdleExpiresAt = Math.min(
                now.plusSeconds(idleTimeoutSeconds).toEpochMilli(),
                stored.absoluteExpiresAtEpochMilli());
        StoredStreamSession refreshed = stored.withActivity(nowMillis, refreshedIdleExpiresAt);
        storeSession(sessionKey, refreshed, secondsUntil(refreshedIdleExpiresAt, now));

        return Optional.of(toConsumedSession(cleanSessionId, refreshed));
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
        String cleanSessionId = sessionId.trim();
        StoredStreamSession stored = fetchSession(hashSessionId(cleanSessionId));
        return stored == null ? Optional.empty() : Optional.of(toConsumedSession(cleanSessionId, stored));
    }

    @Override
    public void revokeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String sessionKey = hashSessionId(sessionId.trim());
        deleteSession(sessionKey);
        markRevokedSessions(sessionKey);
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
        return hasSessionTombstone(hashSessionId(sessionId.trim()))
                || (userId != null && !userId.isBlank() && isUserRevoked(userId));
    }

    @Override
    public boolean isSessionExpired(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String sessionKey = hashSessionId(sessionId.trim());
        StoredStreamSession stored = fetchSession(sessionKey);
        if (stored == null) {
            // Removed from the store: either revoked, past its Valkey TTL, or unknown. None of these may
            // keep an already-open dashboard stream alive.
            return true;
        }
        long nowMillis = Instant.now(clock).toEpochMilli();
        boolean expired = nowMillis >= stored.absoluteExpiresAtEpochMilli()
                || nowMillis >= stored.idleExpiresAtEpochMilli();
        if (expired) {
            deleteSession(sessionKey);
        }
        return expired;
    }

    // -------------------------------------------------------------------------
    // Hash-only Valkey store with bounded in-memory fallback
    // -------------------------------------------------------------------------

    /**
     * SHA-256 hashes the raw cookie value so the raw 256-bit session identifier is never persisted.
     */
    public static String hashSessionId(String rawSessionId) {
        try {
            MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM);
            byte[] hashed = digest.digest(rawSessionId.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private static long secondsUntil(long epochMillis, Instant now) {
        long millis = epochMillis - now.toEpochMilli();
        return Math.max(1L, Duration.ofMillis(millis).getSeconds());
    }

    private void storeSession(String sessionKey, StoredStreamSession stored, long ttlSeconds) {
        if (redisTemplate != null) {
            try {
                String json = objectMapper.writeValueAsString(stored);
                redisTemplate.opsForValue().set(
                        ValkeyKeyConstant.sseStreamSessionKey(sessionKey),
                        json,
                        Duration.ofSeconds(Math.max(1L, ttlSeconds))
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
            fallbackStore.put(sessionKey, stored);
        }
    }

    private StoredStreamSession fetchSession(String sessionKey) {
        if (redisTemplate != null) {
            try {
                String json = redisTemplate.opsForValue().get(ValkeyKeyConstant.sseStreamSessionKey(sessionKey));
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
        return fallbackStore.get(sessionKey);
    }

    private void deleteSession(String sessionKey) {
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(ValkeyKeyConstant.sseStreamSessionKey(sessionKey));
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SECURITY, "sse_stream_session_delete_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .emit();
            }
        }
        fallbackStore.remove(sessionKey);
    }

    private boolean hasSessionTombstone(String sessionKey) {
        if (redisTemplate != null) {
            try {
                if (Boolean.TRUE.equals(redisTemplate.hasKey(ValkeyKeyConstant.sseStreamSessionKey(revocationKey(sessionKey))))) {
                    return true;
                }
            } catch (Exception ex) {
                logRevocationLookupFallback("sse_stream_session_revocation_read_fallback", ex);
            }
        }
        return fallbackRevokedSessions.getOrDefault(sessionKey, 0L) > Instant.now(clock).toEpochMilli();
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

    private void markRevokedSessions(String sessionKey) {
        long expiresAtMillis = Instant.now(clock).plusSeconds(REVOCATION_TTL_SECONDS).toEpochMilli();
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(
                        ValkeyKeyConstant.sseStreamSessionKey(revocationKey(sessionKey)),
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
        fallbackRevokedSessions.put(sessionKey, expiresAtMillis);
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
        fallbackStore.entrySet().removeIf(entry -> {
            StoredStreamSession stored = entry.getValue();
            return nowMillis >= stored.absoluteExpiresAtEpochMilli() || nowMillis >= stored.idleExpiresAtEpochMilli();
        });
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
    private static String revocationKey(String sessionKey) {
        return sessionKey + ":revoked";
    }

    private record StoredStreamSession(
            String userId,
            String email,
            String tenantCode,
            StreamScope scope,
            List<String> authorities,
            long lastActivityAtEpochMilli,
            long idleExpiresAtEpochMilli,
            long absoluteExpiresAtEpochMilli
    ) {

        StoredStreamSession withActivity(long activityAtEpochMilli, long refreshedIdleExpiresAtEpochMilli) {
            return new StoredStreamSession(
                    userId,
                    email,
                    tenantCode,
                    scope,
                    authorities,
                    activityAtEpochMilli,
                    refreshedIdleExpiresAtEpochMilli,
                    absoluteExpiresAtEpochMilli
            );
        }
    }
}
