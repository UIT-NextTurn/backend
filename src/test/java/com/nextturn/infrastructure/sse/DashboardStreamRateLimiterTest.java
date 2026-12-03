package com.nextturn.infrastructure.sse;

import com.nextturn.constant.ValkeyKeyConstant;
import com.nextturn.exception.AppException;
import com.nextturn.exception.system.SystemErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashboardStreamRateLimiterTest {

    private static final String IP = "203.0.113.10";

    private static DashboardStreamRateLimiter inMemoryLimiter(Clock clock) {
        // No StringRedisTemplate => the limiter operates purely on its bounded in-memory fallback.
        return new DashboardStreamRateLimiter(null, clock, 10, 20, 60);
    }

    @Test
    @DisplayName("Enforces 10 stream requests per user per minute")
    void enforcesPerUserLimit() {
        DashboardStreamRateLimiter limiter = inMemoryLimiter(Clock.systemUTC());

        for (int i = 1; i <= 10; i++) {
            assertThatCode(() -> limiter.tryAcquire("user-1", IP))
                    .as("request %d within the 10/user/min cap", i)
                    .doesNotThrowAnyException();
        }

        assertThatThrownBy(() -> limiter.tryAcquire("user-1", IP))
                .isInstanceOfSatisfying(AppException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(429);
                    assertThat(ex.getCode()).isEqualTo(SystemErrorCode.RATE_LIMIT_EXCEEDED.code());
                });
    }

    @Test
    @DisplayName("Enforces 20 stream requests per IP per minute across distinct users")
    void enforcesPerIpLimitAcrossUsers() {
        DashboardStreamRateLimiter limiter = inMemoryLimiter(Clock.systemUTC());

        // 20 distinct users from the same IP: each is under the 10/user cap, but they share one IP bucket.
        for (int i = 1; i <= 20; i++) {
            String user = "user-" + i;
            assertThatCode(() -> limiter.tryAcquire(user, IP))
                    .as("IP request %d within the 20/IP/min cap", i)
                    .doesNotThrowAnyException();
        }

        // 21st request from a brand-new user but the same IP breaches the IP bucket.
        assertThatThrownBy(() -> limiter.tryAcquire("user-21", IP))
                .isInstanceOfSatisfying(AppException.class, ex -> assertThat(ex.getStatus()).isEqualTo(429));
    }

    @Test
    @DisplayName("Allows a request from the same user on a different IP once their IP bucket is full")
    void differentIpIsAnIndependentBucket() {
        DashboardStreamRateLimiter limiter = inMemoryLimiter(Clock.systemUTC());

        for (int i = 1; i <= 20; i++) {
            limiter.tryAcquire("user-" + i, IP);
        }
        assertThatThrownBy(() -> limiter.tryAcquire("user-99", IP))
                .isInstanceOf(AppException.class);

        // Same new user but a different IP: only the (fresh) IP bucket is consulted, and it is empty.
        assertThatCode(() -> limiter.tryAcquire("user-99", "198.51.100.7"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Starts a fresh window after 60 seconds so a blocked user can retry")
    void resetsAfterWindowAdvances() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-03T10:00:00Z"));
        DashboardStreamRateLimiter limiter = inMemoryLimiter(clock);

        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire("user-1", IP);
        }
        assertThatThrownBy(() -> limiter.tryAcquire("user-1", IP)).isInstanceOf(AppException.class);

        clock.advance(Duration.ofSeconds(60));

        assertThatCode(() -> limiter.tryAcquire("user-1", IP))
                .as("first request in the next 60s window is allowed again")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Per-user counter is independent across users sharing an IP")
    void perUserCounterIsIndependentAcrossUsers() {
        DashboardStreamRateLimiter limiter = inMemoryLimiter(Clock.systemUTC());

        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire("user-1", IP);
        }
        // user-1's own bucket is now full regardless of how many users share the IP.
        assertThatThrownBy(() -> limiter.tryAcquire("user-1", IP))
                .isInstanceOf(AppException.class);

        // user-2 starts with a fresh per-user bucket even after user-1 exhausted theirs.
        for (int i = 1; i <= 10; i++) {
            assertThatCode(() -> limiter.tryAcquire("user-2", IP))
                    .as("user-2 request %d within its own cap", i)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("Falls back to the in-memory limiter when Valkey INCR throws")
    void fallsBackToInMemoryWhenValkeyFails() {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.opsForValue()).thenThrow(new RedisConnectionFailureException("valkey down"));

        DashboardStreamRateLimiter limiter =
                new DashboardStreamRateLimiter(brokenRedis, Clock.systemUTC(), 10, 20, 60);

        // Valkey is broken on every call, yet the in-memory buckets keep enforcing the 10/user/min cap.
        for (int i = 1; i <= 10; i++) {
            assertThatCode(() -> limiter.tryAcquire("user-1", IP))
                    .as("request %d survives Valkey failure", i)
                    .doesNotThrowAnyException();
        }

        assertThatThrownBy(() -> limiter.tryAcquire("user-1", IP))
                .isInstanceOfSatisfying(AppException.class, ex -> assertThat(ex.getStatus()).isEqualTo(429));
    }

    @Test
    @DisplayName("Uses Valkey INCR with EXPIRE on the first hit for a fixed window")
    void usesValkeyIncrementWithExpireOnFirstHit() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(anyString())).thenReturn(1L, 2L, 3L);

        DashboardStreamRateLimiter limiter = new DashboardStreamRateLimiter(redis, Clock.systemUTC(), 2, 20, 60);

        String userKey = ValkeyKeyConstant.sseRateLimitUserKey("user-1");
        String ipKey = ValkeyKeyConstant.sseRateLimitIpKey(IP);

        // 1st request: user INCR==1, ip INCR==2 -> both within their caps (user<=2, ip<=20).
        assertThatCode(() -> limiter.tryAcquire("user-1", IP)).doesNotThrowAnyException();
        // 2nd request: user INCR==3 breaches the 2/user cap.
        assertThatThrownBy(() -> limiter.tryAcquire("user-1", IP)).isInstanceOf(AppException.class);

        // EXPIRE is applied only on the first INCR of a keyed counter (window start), mirroring OtpServiceImpl.
        // user-1 is incremented twice (1 then 3); the IP is incremented once (2) because user-1 is rejected first.
        verify(valueOps, times(2)).increment(userKey);
        verify(valueOps).increment(ipKey);
        verify(redis, times(1)).expire(userKey, Duration.ofSeconds(60));
        // The IP counter's first INCR was 2 (not a window start), so it must never receive an EXPIRE.
        verify(redis, never()).expire(eq(ipKey), any(Duration.class));
    }

    @Test
    @DisplayName("Bootstrap minting enforces 10/user/min without charging the failed-exchange IP bucket")
    void bootstrapLimit_EnforcesPerUserOnly() {
        DashboardStreamRateLimiter limiter = inMemoryLimiter(Clock.systemUTC());

        for (int i = 1; i <= 10; i++) {
            assertThatCode(() -> limiter.tryAcquireBootstrap("user-1"))
                    .as("bootstrap request %d within the 10/user cap", i)
                    .doesNotThrowAnyException();
        }

        assertThatThrownBy(() -> limiter.tryAcquireBootstrap("user-1"))
                .isInstanceOfSatisfying(AppException.class, ex -> assertThat(ex.getStatus()).isEqualTo(429));

        // A different user is unaffected by user-1 exhausting their bootstrap budget.
        assertThatCode(() -> limiter.tryAcquireBootstrap("user-2")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Failed exchanges enforce 20/IP/min independently of the user bootstrap limit")
    void failedExchange_EnforcesPerIpOnly() {
        DashboardStreamRateLimiter limiter = inMemoryLimiter(Clock.systemUTC());

        for (int i = 1; i <= 20; i++) {
            assertThatCode(() -> limiter.tryAcquireFailedExchange(IP))
                    .as("failed exchange %d within the 20/IP cap", i)
                    .doesNotThrowAnyException();
        }

        assertThatThrownBy(() -> limiter.tryAcquireFailedExchange(IP))
                .isInstanceOfSatisfying(AppException.class, ex -> assertThat(ex.getStatus()).isEqualTo(429));

        // The 10/user bootstrap budget is untouched by failed exchanges.
        assertThatCode(() -> limiter.tryAcquireBootstrap("user-1")).doesNotThrowAnyException();
    }

    /**
     * Deterministic {@link Clock} whose instant can be advanced by tests.
     */
    private static final class MutableClock extends Clock {

        private volatile Instant instant;

        private MutableClock(Instant start) {
            this.instant = start;
        }

        private void advance(Duration delta) {
            this.instant = this.instant.plus(delta);
        }

        @Override
        public Instant instant() {
            return instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}