package com.nextturn.service.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.service.dashboard.DashboardStreamSessionService.ConsumedStreamSession;
import com.nextturn.service.dashboard.DashboardStreamSessionService.IssuedSession;
import com.nextturn.service.dashboard.DashboardStreamTokenService.StreamScope;
import com.nextturn.service.dashboard.impl.DashboardStreamSessionServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the opaque {@code nt_stream_session} session store: issuance, resolution, TTL expiry,
 * per-session revocation, and per-user revocation (Ticket 3B).
 */
class DashboardStreamSessionServiceTest {

    private static final Instant ISSUED_AT = Instant.parse("2026-12-03T08:00:00Z");
    private static final long TEN_HOURS_SECONDS = 36_000L;
    private static final long IDLE_TIMEOUT_SECONDS = 1_800L;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private MutableClock clock;
    private DashboardStreamSessionService sessionService;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(ISSUED_AT);
        sessionService = new DashboardStreamSessionServiceImpl(
                null, objectMapper, clock, TEN_HOURS_SECONDS, IDLE_TIMEOUT_SECONDS);
    }

    private IssuedSession issueTenantSession(List<String> authorities) {
        return sessionService.issueSession(
                "user-1", "admin@nextturn.vn", "clinic-alpha",
                StreamScope.TENANT_DASHBOARD, authorities);
    }

    @Test
    @DisplayName("Issuing a session returns an opaque 256-bit identifier that resolves to the bound principal")
    void issuedSession_ResolvesToBoundPrincipal() {
        IssuedSession issued = issueTenantSession(List.of("ROLE_TENANT_ADMIN", "ROLE_TENANT_ADMIN"));

        assertThat(issued.sessionId()).hasSize(43); // 32 random bytes -> unpadded Base64 URL
        assertThat(issued.expiresInSeconds()).isEqualTo(TEN_HOURS_SECONDS);
        assertThat(issued.expiresAt()).isEqualTo(ISSUED_AT.plusSeconds(TEN_HOURS_SECONDS));

        Optional<ConsumedStreamSession> resolved = sessionService.resolveSession(issued.sessionId());
        assertThat(resolved).isPresent();
        assertThat(resolved.get().userId()).isEqualTo("user-1");
        assertThat(resolved.get().email()).isEqualTo("admin@nextturn.vn");
        assertThat(resolved.get().tenantCode()).isEqualTo("clinic-alpha");
        assertThat(resolved.get().scope()).isEqualTo(StreamScope.TENANT_DASHBOARD);
        assertThat(resolved.get().authorities()).containsExactly("ROLE_TENANT_ADMIN");
    }

    @Test
    @DisplayName("A session expires after its configured 10-hour absolute TTL")
    void session_ExpiresAfterTtl() {
        IssuedSession issued = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));

        // Keep the idle timeout refreshed so only the absolute cap can expire it.
        for (int elapsed = 0; elapsed < 35_700; elapsed += 1_700) {
            clock.advanceSeconds(1_700);
            assertThat(sessionService.resolveSession(issued.sessionId())).isPresent();
        }

        clock.advanceSeconds(400);
        assertThat(sessionService.resolveSession(issued.sessionId())).isEmpty();
    }

    @Test
    @DisplayName("A session expires after 30 minutes without an accepted stream connection")
    void session_ExpiresAfterIdleTimeout() {
        IssuedSession issued = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));

        clock.advanceSeconds(IDLE_TIMEOUT_SECONDS - 1);
        assertThat(sessionService.resolveSession(issued.sessionId())).isPresent();

        clock.advanceSeconds(IDLE_TIMEOUT_SECONDS + 1);
        assertThat(sessionService.resolveSession(issued.sessionId())).isEmpty();
    }

    @Test
    @DisplayName("Accepting a stream connection refreshes the 30-minute idle timeout")
    void resolveSession_RefreshesIdleTimeout() {
        IssuedSession issued = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));

        clock.advanceSeconds(1_700);
        assertThat(sessionService.resolveSession(issued.sessionId())).isPresent();

        clock.advanceSeconds(1_700);
        assertThat(sessionService.resolveSession(issued.sessionId())).isPresent();

        clock.advanceSeconds(1_801);
        assertThat(sessionService.resolveSession(issued.sessionId())).isEmpty();
    }

    @Test
    @DisplayName("The raw session identifier is never used as the stored Valkey key (SHA-256 only)")
    void issueSession_StoresOnlyTheSessionHash() throws Exception {
        StringRedisTemplate redis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> valueOps =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        org.mockito.Mockito.when(redis.opsForValue()).thenReturn(valueOps);
        DashboardStreamSessionService hashingService = new DashboardStreamSessionServiceImpl(
                redis, objectMapper, clock, TEN_HOURS_SECONDS, IDLE_TIMEOUT_SECONDS);

        IssuedSession issued = hashingService.issueSession(
                "user-1", "admin@nextturn.vn", "clinic-alpha",
                StreamScope.TENANT_DASHBOARD, List.of("ROLE_TENANT_ADMIN"));

        String expectedHash = DashboardStreamSessionServiceImpl.hashSessionId(issued.sessionId());
        org.mockito.Mockito.verify(valueOps).set(
                org.mockito.ArgumentMatchers.eq(
                        com.nextturn.constant.ValkeyKeyConstant.sseStreamSessionKey(expectedHash)),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(Duration.class));
    }

    @Test
    @DisplayName("Revoking one session rejects that session only while other sessions keep working")
    void revokeSession_InvalidatesOnlyThatSession() {
        IssuedSession first = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));
        IssuedSession second = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));

        sessionService.revokeSession(first.sessionId());

        assertThat(sessionService.resolveSession(first.sessionId())).isEmpty();
        assertThat(sessionService.resolveSession(second.sessionId())).isPresent();
    }

    @Test
    @DisplayName("A revoked session is reported as revoked even though it is gone from the store")
    void revokedSession_IsReportedAsRevoked() {
        IssuedSession issued = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));

        sessionService.revokeSession(issued.sessionId());

        assertThat(sessionService.isSessionRevoked(issued.sessionId(), "user-1")).isTrue();
        assertThat(sessionService.isSessionRevoked(issued.sessionId(), null)).isTrue();
        assertThat(sessionService.resolveSession(issued.sessionId())).isEmpty();
    }

    @Test
    @DisplayName("inspectSession still reports the bound user of a revoked session for audit and error attribution")
    void inspectSession_ReportsBoundUserAfterRevocation() {
        IssuedSession issued = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));

        sessionService.revokeAllForUser("user-1");

        assertThat(sessionService.resolveSession(issued.sessionId())).isEmpty();
        assertThat(sessionService.inspectSession(issued.sessionId()))
                .get()
                .extracting(ConsumedStreamSession::userId)
                .isEqualTo("user-1");
    }

    @Test
    @DisplayName("Only tombstoned sessions or users count as revoked; unknown identifiers do not")
    void isSessionRevoked_DistinguishesTombstonesFromUnknown() {
        IssuedSession revoked = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));
        IssuedSession userRevoked = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));

        sessionService.revokeSession(revoked.sessionId());
        sessionService.revokeAllForUser("user-1");

        assertThat(sessionService.isSessionRevoked(revoked.sessionId(), "user-1")).isTrue();
        assertThat(sessionService.isSessionRevoked(userRevoked.sessionId(), "user-1")).isTrue();
        assertThat(sessionService.isSessionRevoked("never-issued", "someone-else")).isFalse();
    }

    @Test
    @DisplayName("An unknown session identifier resolves empty without being reported as explicitly revoked")
    void unknownSession_ResolvesEmptyWithoutRevocationTombstone() {
        assertThat(sessionService.resolveSession("not-a-real-session")).isEmpty();
        assertThat(sessionService.isSessionRevoked("not-a-real-session", "user-1")).isFalse();
    }

    @Test
    @DisplayName("Revoking all sessions for a user rejects every session bound to that user only")
    void revokeAllForUser_InvalidatesEverySessionOfThatUser() {
        IssuedSession first = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));
        IssuedSession second = issueTenantSession(List.of("ROLE_TENANT_ADMIN"));
        IssuedSession otherUser = sessionService.issueSession(
                "user-2", "other@nextturn.vn", "clinic-beta",
                StreamScope.TENANT_DASHBOARD, List.of("ROLE_TENANT_ADMIN"));

        sessionService.revokeAllForUser("user-1");

        assertThat(sessionService.isSessionRevoked(first.sessionId(), "user-1")).isTrue();
        assertThat(sessionService.isSessionRevoked(second.sessionId(), "user-1")).isTrue();
        assertThat(sessionService.resolveSession(first.sessionId())).isEmpty();
        assertThat(sessionService.resolveSession(second.sessionId())).isEmpty();
        assertThat(sessionService.resolveSession(otherUser.sessionId())).isPresent();
        assertThat(sessionService.isSessionRevoked(otherUser.sessionId(), "user-2")).isFalse();
    }

    @Test
    @DisplayName("Platform sessions never carry a tenant code even if one is supplied")
    void platformScope_DropsTenantCode() {
        IssuedSession issued = sessionService.issueSession(
                "superuser", "root@nextturn.vn", "clinic-alpha",
                StreamScope.PLATFORM_DASHBOARD, List.of("ROLE_SUPERADMIN"));

        ConsumedStreamSession resolved = sessionService.resolveSession(issued.sessionId()).orElseThrow();
        assertThat(resolved.scope()).isEqualTo(StreamScope.PLATFORM_DASHBOARD);
        assertThat(resolved.tenantCode()).isNull();
    }

    /**
     * Deterministic clock advanced explicitly by tests.
     */
    static final class MutableClock extends Clock {

        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plus(Duration.ofSeconds(seconds));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}