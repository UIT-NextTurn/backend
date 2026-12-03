package com.nextturn.infrastructure.sse;

import com.nextturn.constant.ValkeyKeyConstant;
import com.nextturn.exception.AppException;
import com.nextturn.exception.system.SystemErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed-window rate limiter guarding dashboard SSE stream endpoints: 10 requests per user per minute and
 * 20 requests per client IP per minute (Phase 3 Ticket 3A).
 * <p>
 * Valkey {@code INCR} + {@code EXPIRE}-on-first-hit is the source of truth (mirroring {@code OtpServiceImpl});
 * a bounded {@link ConcurrentHashMap} fallback keeps the endpoint protected and testable when Valkey is absent
 * or degraded. Breaching either bucket raises {@link SystemErrorCode#RATE_LIMIT_EXCEEDED} which the global
 * handler maps to HTTP 429 + {@code Retry-After}.
 */
@Component
public class DashboardStreamRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(DashboardStreamRateLimiter.class);

    public static final int DEFAULT_MAX_PER_USER_PER_MINUTE = 10;
    public static final int DEFAULT_MAX_PER_IP_PER_MINUTE = 20;
    public static final long DEFAULT_WINDOW_SECONDS = 60L;
    private static final int MAX_FALLBACK_ENTRIES = 10_000;

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;
    private final int maxPerUserPerMinute;
    private final int maxPerIpPerMinute;
    private final long windowSeconds;

    /** Concurrency-safe per-bucket window counters used when Valkey is unavailable. */
    private final ConcurrentHashMap<String, WindowCounter> fallbackCounters = new ConcurrentHashMap<>();

    @Autowired
    public DashboardStreamRateLimiter(
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Value("${nextturn.sse.rate-limit.max-per-user-per-minute:10}") int maxPerUserPerMinute,
            @Value("${nextturn.sse.rate-limit.max-per-ip-per-minute:20}") int maxPerIpPerMinute,
            @Value("${nextturn.sse.rate-limit.window-seconds:60}") long windowSeconds
    ) {
        this(redisTemplate, Clock.systemDefaultZone(), maxPerUserPerMinute, maxPerIpPerMinute, windowSeconds);
    }

    public DashboardStreamRateLimiter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            int maxPerUserPerMinute,
            int maxPerIpPerMinute,
            long windowSeconds
    ) {
        this.redisTemplate = redisTemplate;
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
        this.maxPerUserPerMinute = Math.max(1, maxPerUserPerMinute);
        this.maxPerIpPerMinute = Math.max(1, maxPerIpPerMinute);
        this.windowSeconds = Math.max(1L, windowSeconds);
    }

    /**
     * Consumes one token from the caller's per-user bucket only (10/user/min) for the
     * {@code stream-token} bootstrap endpoint.
     *
     * @throws AppException with {@link SystemErrorCode#RATE_LIMIT_EXCEEDED} (HTTP 429) when exhausted.
     */
    public void tryAcquireBootstrap(String userId) {
        if (isOverLimit(ValkeyKeyConstant.sseRateLimitUserKey(userId), maxPerUserPerMinute, "user")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Bạn đã tạo token kết nối dashboard quá nhiều lần (" + maxPerUserPerMinute + " lần/phút). Vui lòng thử lại sau."
            );
        }
    }

    /**
     * Consumes one token from the client-IP bucket only (20/IP/min). Used exclusively for
     * <em>failed</em> {@code stream-session} exchanges so successful connections never burn the
     * failed-attempt budget.
     *
     * @throws AppException with {@link SystemErrorCode#RATE_LIMIT_EXCEEDED} (HTTP 429) when exhausted.
     */
    public void tryAcquireFailedExchange(String clientIp) {
        if (isOverLimit(ValkeyKeyConstant.sseRateLimitIpKey(clientIp), maxPerIpPerMinute, "ip")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Địa chỉ IP của bạn đã có quá nhiều lần tạo phiên dashboard thất bại (" + maxPerIpPerMinute + " lần/phút). Vui lòng thử lại sau."
            );
        }
    }

    /**
     * Consumes one token from the caller's per-user and per-IP buckets.
     *
     * @throws AppException with {@link SystemErrorCode#RATE_LIMIT_EXCEEDED} (HTTP 429) when either bucket is exhausted.
     */
    public void tryAcquire(String userId, String clientIp) {
        if (isOverLimit(ValkeyKeyConstant.sseRateLimitUserKey(userId), maxPerUserPerMinute, "user")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Bạn đã mở dashboard stream quá nhiều lần (" + maxPerUserPerMinute + " lần/phút). Vui lòng thử lại sau."
            );
        }
        if (isOverLimit(ValkeyKeyConstant.sseRateLimitIpKey(clientIp), maxPerIpPerMinute, "ip")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Địa chỉ IP của bạn đã mở dashboard stream quá nhiều lần (" + maxPerIpPerMinute + " lần/phút). Vui lòng thử lại sau."
            );
        }
    }

    private boolean isOverLimit(String key, int limit, String bucket) {
        long count = increment(key);
        if (count <= limit) {
            return false;
        }
        LogContract.warn(log, LogDomain.SYSTEM, "sse_rate_limit_exceeded")
                .outcome(LogOutcome.REJECTED)
                .field("bucket", bucket)
                .field("limit", limit)
                .field("count", count)
                .field("windowSeconds", windowSeconds)
                .emit();
        return true;
    }

    private long increment(String key) {
        if (redisTemplate != null) {
            try {
                return incrementInValkey(key);
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SYSTEM, "sse_rate_limit_valkey_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .field("windowSeconds", windowSeconds)
                        .emit();
            }
        }
        return incrementInMemory(key);
    }

    private long incrementInValkey(String key) {
        Long value = redisTemplate.opsForValue().increment(key);
        long count = value != null ? value : 1L;
        if (count == 1L) {
            redisTemplate.expire(key, Duration.ofSeconds(windowSeconds));
        }
        return count;
    }

    private long incrementInMemory(String key) {
        long now = Instant.now(clock).getEpochSecond();
        long windowStart = now - Math.floorMod(now, windowSeconds);
        WindowCounter counter = fallbackCounters.compute(key, (k, existing) -> {
            if (existing == null || existing.windowStart() != windowStart) {
                return new WindowCounter(windowStart, new AtomicLong(1L));
            }
            existing.hits().incrementAndGet();
            return existing;
        });
        pruneExpiredFallbackCounters(windowStart);
        return counter.hits().get();
    }

    private void pruneExpiredFallbackCounters(long currentWindowStart) {
        if (fallbackCounters.size() < MAX_FALLBACK_ENTRIES) {
            return;
        }
        fallbackCounters.entrySet().removeIf(entry -> entry.getValue().windowStart() < currentWindowStart);
    }

    private record WindowCounter(long windowStart, AtomicLong hits) {
    }
}