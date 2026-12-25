package com.nextturn.infrastructure.security;

import com.nextturn.exception.AppException;
import com.nextturn.exception.system.SystemErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicTicketRateLimiterTest {

    private static final Instant BASE_TIME = Instant.parse("2026-06-15T10:00:00Z");

    @Test
    @DisplayName("Enforces per-IP limit on ticket details lookup and throws RATE_LIMIT_EXCEEDED")
    void detailsRateLimitPerIp() {
        PublicTicketRateLimiter limiter = new PublicTicketRateLimiter(
                null, Clock.fixed(BASE_TIME, ZoneOffset.UTC), 2, 2, 2, 2, 60, 300);

        limiter.tryAcquireTicketDetails("203.0.113.10");
        limiter.tryAcquireTicketDetails("203.0.113.10");

        assertThatThrownBy(() -> limiter.tryAcquireTicketDetails("203.0.113.10"))
                .isInstanceOf(AppException.class)
                .satisfies(ex -> {
                    AppException appEx = (AppException) ex;
                    assertThat(appEx.getCode()).isEqualTo(SystemErrorCode.RATE_LIMIT_EXCEEDED.code());
                    assertThat(appEx.getHttpStatus()).isEqualTo(SystemErrorCode.RATE_LIMIT_EXCEEDED.httpStatus());
                });

        // Different IP remains unaffected
        limiter.tryAcquireTicketDetails("203.0.113.11");
    }

    @Test
    @DisplayName("Enforces per-phone limit on ticket recovery across rotating IPs")
    void recoverRateLimitPerPhoneAcrossIps() {
        PublicTicketRateLimiter limiter = new PublicTicketRateLimiter(
                null, Clock.fixed(BASE_TIME, ZoneOffset.UTC), 10, 10, 10, 2, 60, 300);

        limiter.tryAcquireTicketRecover("203.0.113.1", "0901234567");
        limiter.tryAcquireTicketRecover("203.0.113.2", "0901234567");

        assertThatThrownBy(() -> limiter.tryAcquireTicketRecover("203.0.113.3", "0901234567"))
                .isInstanceOf(AppException.class)
                .satisfies(ex -> {
                    AppException appEx = (AppException) ex;
                    assertThat(appEx.getCode()).isEqualTo(SystemErrorCode.RATE_LIMIT_EXCEEDED.code());
                    assertThat(appEx.getHttpStatus()).isEqualTo(SystemErrorCode.RATE_LIMIT_EXCEEDED.httpStatus());
                });
    }
}
