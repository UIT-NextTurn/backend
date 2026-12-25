package com.nextturn.infrastructure.security;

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
 * Backend fixed-window rate limiter protecting {@code /api/v1/public/tickets/**} endpoints
 * so direct requests routed through Caddy cannot bypass frontend BFF limits.
 * <p>
 * Uses Valkey {@code INCR} + {@code EXPIRE} when available, with a bounded
 * {@link ConcurrentHashMap} fallback for resilience and unit testing. Breaching any bucket
 * throws {@link AppException} with {@link SystemErrorCode#RATE_LIMIT_EXCEEDED} (HTTP 429).
 */
@Component
public class PublicTicketRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(PublicTicketRateLimiter.class);

    public static final int DEFAULT_DETAILS_MAX_PER_IP_PER_MINUTE = 60;
    public static final int DEFAULT_STREAM_MAX_PER_IP_PER_MINUTE = 30;
    public static final int DEFAULT_RECOVER_MAX_PER_IP_PER_MINUTE = 20;
    public static final int DEFAULT_RECOVER_MAX_PER_PHONE_PER_WINDOW = 10;
    public static final long DEFAULT_IP_WINDOW_SECONDS = 60L;
    public static final long DEFAULT_PHONE_WINDOW_SECONDS = 300L;
    private static final int MAX_FALLBACK_ENTRIES = 10_000;

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;
    private final int detailsMaxPerIpPerMinute;
    private final int streamMaxPerIpPerMinute;
    private final int recoverMaxPerIpPerMinute;
    private final int recoverMaxPerPhonePerWindow;
    private final long ipWindowSeconds;
    private final long phoneWindowSeconds;

    private final ConcurrentHashMap<String, WindowCounter> fallbackCounters = new ConcurrentHashMap<>();

    @Autowired
    public PublicTicketRateLimiter(
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Value("${nextturn.public-ticket.rate-limit.details-max-per-ip-per-minute:60}") int detailsMaxPerIpPerMinute,
            @Value("${nextturn.public-ticket.rate-limit.stream-max-per-ip-per-minute:30}") int streamMaxPerIpPerMinute,
            @Value("${nextturn.public-ticket.rate-limit.recover-max-per-ip-per-minute:20}") int recoverMaxPerIpPerMinute,
            @Value("${nextturn.public-ticket.rate-limit.recover-max-per-phone-per-window:10}") int recoverMaxPerPhonePerWindow,
            @Value("${nextturn.public-ticket.rate-limit.ip-window-seconds:60}") long ipWindowSeconds,
            @Value("${nextturn.public-ticket.rate-limit.phone-window-seconds:300}") long phoneWindowSeconds
    ) {
        this(
                redisTemplate,
                Clock.systemUTC(),
                detailsMaxPerIpPerMinute,
                streamMaxPerIpPerMinute,
                recoverMaxPerIpPerMinute,
                recoverMaxPerPhonePerWindow,
                ipWindowSeconds,
                phoneWindowSeconds
        );
    }

    public PublicTicketRateLimiter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            int detailsMaxPerIpPerMinute,
            int streamMaxPerIpPerMinute,
            int recoverMaxPerIpPerMinute,
            int recoverMaxPerPhonePerWindow,
            long ipWindowSeconds,
            long phoneWindowSeconds
    ) {
        this.redisTemplate = redisTemplate;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.detailsMaxPerIpPerMinute = Math.max(1, detailsMaxPerIpPerMinute);
        this.streamMaxPerIpPerMinute = Math.max(1, streamMaxPerIpPerMinute);
        this.recoverMaxPerIpPerMinute = Math.max(1, recoverMaxPerIpPerMinute);
        this.recoverMaxPerPhonePerWindow = Math.max(1, recoverMaxPerPhonePerWindow);
        this.ipWindowSeconds = Math.max(1L, ipWindowSeconds);
        this.phoneWindowSeconds = Math.max(1L, phoneWindowSeconds);
    }

    public void tryAcquireTicketDetails(String clientIp) {
        String key = ValkeyKeyConstant.publicTicketRateLimitIpKey("details", clientIp);
        if (isOverLimit(key, detailsMaxPerIpPerMinute, ipWindowSeconds, "details_ip")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Bạn đã tra cứu phiếu quá nhiều lần. Vui lòng thử lại sau."
            );
        }
    }

    public void tryAcquireTicketStream(String clientIp) {
        String key = ValkeyKeyConstant.publicTicketRateLimitIpKey("stream", clientIp);
        if (isOverLimit(key, streamMaxPerIpPerMinute, ipWindowSeconds, "stream_ip")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Bạn đã mở kết nối theo dõi phiếu quá nhiều lần. Vui lòng thử lại sau."
            );
        }
    }

    public void tryAcquireTicketRecover(String clientIp, String customerPhone) {
        String ipKey = ValkeyKeyConstant.publicTicketRateLimitIpKey("recover", clientIp);
        if (isOverLimit(ipKey, recoverMaxPerIpPerMinute, ipWindowSeconds, "recover_ip")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Bạn đã tra cứu khôi phục phiếu quá nhiều lần. Vui lòng thử lại sau."
            );
        }
        if (customerPhone != null && !customerPhone.isBlank()) {
            String phoneKey = ValkeyKeyConstant.publicTicketRateLimitPhoneKey("recover", customerPhone);
            if (isOverLimit(phoneKey, recoverMaxPerPhonePerWindow, phoneWindowSeconds, "recover_phone")) {
                throw new AppException(
                        SystemErrorCode.RATE_LIMIT_EXCEEDED,
                        "Số điện thoại này đã được tra cứu khôi phục quá nhiều lần. Vui lòng thử lại sau."
                );
            }
        }
    }

    public void tryAcquireTicketIssue(String clientIp, String customerPhone) {
        String ipKey = ValkeyKeyConstant.publicTicketRateLimitIpKey("issue", clientIp);
        if (isOverLimit(ipKey, recoverMaxPerIpPerMinute, ipWindowSeconds, "issue_ip")) {
            throw new AppException(
                    SystemErrorCode.RATE_LIMIT_EXCEEDED,
                    "Bạn đã gửi yêu cầu cấp phiếu quá nhiều lần. Vui lòng thử lại sau."
            );
        }
        if (customerPhone != null && !customerPhone.isBlank()) {
            String phoneKey = ValkeyKeyConstant.publicTicketRateLimitPhoneKey("issue", customerPhone);
            if (isOverLimit(phoneKey, recoverMaxPerPhonePerWindow, phoneWindowSeconds, "issue_phone")) {
                throw new AppException(
                        SystemErrorCode.RATE_LIMIT_EXCEEDED,
                        "Số điện thoại này đã gửi yêu cầu cấp phiếu quá nhiều lần. Vui lòng thử lại sau."
                );
            }
        }
    }

    private boolean isOverLimit(String key, int limit, long windowSeconds, String bucket) {
        long count = increment(key, windowSeconds);
        if (count <= limit) {
            return false;
        }
        LogContract.warn(log, LogDomain.SECURITY, "public_ticket_rate_limit_exceeded")
                .outcome(LogOutcome.REJECTED)
                .field("bucket", bucket)
                .field("limit", limit)
                .field("count", count)
                .field("windowSeconds", windowSeconds)
                .emit();
        return true;
    }

    private long increment(String key, long windowSeconds) {
        if (redisTemplate != null) {
            try {
                return incrementInValkey(key, windowSeconds);
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.SECURITY, "public_ticket_rate_limit_valkey_fallback")
                        .outcome(LogOutcome.DEGRADED)
                        .cause(ex)
                        .field("windowSeconds", windowSeconds)
                        .emit();
            }
        }
        return incrementInMemory(key, windowSeconds);
    }

    private long incrementInValkey(String key, long windowSeconds) {
        Long value = redisTemplate.opsForValue().increment(key);
        long count = value != null ? value : 1L;
        if (count == 1L) {
            redisTemplate.expire(key, Duration.ofSeconds(windowSeconds));
        }
        return count;
    }

    private long incrementInMemory(String key, long windowSeconds) {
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
