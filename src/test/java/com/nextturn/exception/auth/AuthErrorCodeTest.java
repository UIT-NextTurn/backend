package com.nextturn.exception.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies Ticket 3B exposes a dedicated {@code AUTH_023 SESSION_REVOKED} error code so revoked
 * Dashboard stream sessions are distinguishable from generic {@code 401 Unauthorized} responses.
 */
class AuthErrorCodeTest {

    @Test
    @DisplayName("SESSION_REVOKED maps to AUTH_023 with HTTP 401")
    void sessionRevoked_IsAuth023Unauthorized() {
        assertThat(AuthErrorCode.SESSION_REVOKED.code()).isEqualTo("AUTH_023");
        assertThat(AuthErrorCode.SESSION_REVOKED.httpStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(AuthErrorCode.SESSION_REVOKED.message()).isEqualTo("Dashboard stream session has been revoked");
    }
}