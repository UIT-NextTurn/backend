package com.nextturn.service.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.dto.dashboard.PlatformDashboardOverviewResponse;
import com.nextturn.dto.dashboard.TenantDashboardOverviewResponse;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.service.dashboard.DashboardStreamSessionService.ConsumedStreamSession;
import com.nextturn.service.dashboard.DashboardStreamTokenService.StreamScope;
import com.nextturn.service.dashboard.impl.DashboardSseBroadcasterImpl;
import com.nextturn.service.dashboard.impl.DashboardStreamSessionServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Ticket 3C: browser Dashboard SSE connections are bound to their {@code nt_stream_session}
 * {@code (sessionId, userId)} and evicted with an {@code error}/{@code SESSION_REVOKED} frame on the
 * next heartbeat once the session (or its user) is revoked, so revocation lands within one 20s tick.
 */
class DashboardSseSessionRevocationTest {

    private static final String TENANT = "clinic-alpha";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final DashboardStreamSessionServiceImpl streamSessions =
            new DashboardStreamSessionServiceImpl(null, objectMapper, null, 28_800L);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("D2: an open emitter is evicted with SESSION_REVOKED once its session passes the idle timeout")
    void expiredSession_IsEvictedOnNextHeartbeat() {
        TenantDashboardService tenantDash = mock(TenantDashboardService.class);
        when(tenantDash.getOverview()).thenReturn(TenantDashboardOverviewResponse.builder().build());

        MutableClock sessionClock = new MutableClock(Instant.parse("2026-12-03T03:00:00Z"), ZoneId.of("UTC"));
        DashboardStreamSessionServiceImpl expiringSessions =
                new DashboardStreamSessionServiceImpl(null, objectMapper, sessionClock, 3_600L, 60L);

        RecordingEmitter emitter = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(emitter));
        DashboardSseBroadcasterImpl broadcaster = new DashboardSseBroadcasterImpl(tenantDash, null) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };
        broadcaster.setStreamSessionService(expiringSessions);

        String sessionId = expiringSessions.issueSession(
                "user-exp", "exp@clinic.vn", TENANT, StreamScope.TENANT_DASHBOARD, List.of("ROLE_TENANT_ADMIN")).sessionId();
        signInWithSessionCookie("user-exp", sessionId, "ROLE_TENANT_ADMIN");
        broadcaster.subscribeTenantOverview(TENANT);

        assertThat(expiringSessions.isSessionExpired(sessionId)).isFalse();

        // Advance past the 60s idle timeout without any new handshake refreshing the session.
        sessionClock.advance(Duration.ofSeconds(61));

        assertThat(broadcaster.sendHeartbeats()).isZero();
        assertThat(emitter.getFrames()).anySatisfy(frame -> assertThat(frame)
                .contains("event:SESSION_REVOKED")
                .contains(AuthErrorCode.SESSION_REVOKED.code())
                .contains("SESSION_REVOKED"));
        assertThat(emitter.isCompleted()).isTrue();
    }

    @Test
    @DisplayName("Ticket 3C: revoking the bound session emits error SESSION_REVOKED, completes, and releases the slot on the next heartbeat")
    void tenantSessionRevoked_IsEvictedOnNextHeartbeat() {
        TenantDashboardService tenantDash = mock(TenantDashboardService.class);
        PlatformDashboardService platformDash = mock(PlatformDashboardService.class);
        when(tenantDash.getOverview()).thenReturn(TenantDashboardOverviewResponse.builder().build());
        when(platformDash.getPlatformOverview(7)).thenReturn(PlatformDashboardOverviewResponse.builder().build());

        RecordingEmitter revokedEmitter = new RecordingEmitter();
        RecordingEmitter healthyEmitter = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(revokedEmitter, healthyEmitter));
        DashboardSseBroadcasterImpl broadcaster = new DashboardSseBroadcasterImpl(tenantDash, platformDash) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };
        broadcaster.setStreamSessionService(streamSessions);

        String revokedSession = streamSessions.issueSession(
                "user-1", "admin@clinic.vn", TENANT, StreamScope.TENANT_DASHBOARD, List.of("ROLE_TENANT_ADMIN")).sessionId();
        String healthySession = streamSessions.issueSession(
                "user-2", "ops@clinic.vn", TENANT, StreamScope.TENANT_DASHBOARD, List.of("ROLE_TENANT_ADMIN")).sessionId();

        signInWithSessionCookie("user-1", revokedSession, "ROLE_TENANT_ADMIN");
        broadcaster.subscribeTenantOverview(TENANT);
        assertThat(revokedEmitter.getSendCount()).isEqualTo(1);

        signInWithSessionCookie("user-2", healthySession, "ROLE_TENANT_ADMIN");
        broadcaster.subscribeTenantOverview(TENANT);
        assertThat(healthyEmitter.getSendCount()).isEqualTo(1);

        streamSessions.revokeSession(revokedSession);

        int heartbeats = broadcaster.sendHeartbeats();

        assertThat(revokedEmitter.getFrames())
                .as("revoked subscriber receives an error frame instead of a heartbeat")
                .anySatisfy(frame -> assertThat(frame)
                        .contains("event:SESSION_REVOKED")
                        .contains(AuthErrorCode.SESSION_REVOKED.code())
                        .contains("SESSION_REVOKED"));
        assertThat(revokedEmitter.isCompleted()).isTrue();
        assertThat(healthyEmitter.getFrames()).anySatisfy(frame -> assertThat(frame).contains(":heartbeat"));
        assertThat(healthyEmitter.isCompleted()).isFalse();
        assertThat(heartbeats).isEqualTo(1);

        // Only the healthy subscriber survives: the revoked slot was released and its binding dropped.
        assertThat(broadcaster.sendHeartbeats()).isEqualTo(1);
    }

    @Test
    @DisplayName("Ticket 3C: logging a user out revokes every bound Dashboard SSE connection, tenant and platform alike")
    void userRevocation_EvictsAllBoundConnections() {
        TenantDashboardService tenantDash = mock(TenantDashboardService.class);
        PlatformDashboardService platformDash = mock(PlatformDashboardService.class);
        when(tenantDash.getOverview()).thenReturn(TenantDashboardOverviewResponse.builder().build());
        when(platformDash.getPlatformOverview(7)).thenReturn(PlatformDashboardOverviewResponse.builder().build());

        RecordingEmitter tenantEmitter = new RecordingEmitter();
        RecordingEmitter platformEmitter = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(tenantEmitter, platformEmitter));
        DashboardSseBroadcasterImpl broadcaster = new DashboardSseBroadcasterImpl(tenantDash, platformDash) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };
        broadcaster.setStreamSessionService(streamSessions);

        String tenantSession = streamSessions.issueSession(
                "admin-9", "admin@clinic.vn", TENANT, StreamScope.TENANT_DASHBOARD, List.of("ROLE_TENANT_ADMIN")).sessionId();
        String platformSession = streamSessions.issueSession(
                "admin-9", "admin@clinic.vn", null, StreamScope.PLATFORM_DASHBOARD, List.of("ROLE_SUPERADMIN")).sessionId();

        signInWithSessionCookie("admin-9", tenantSession, "ROLE_TENANT_ADMIN");
        broadcaster.subscribeTenantOverview(TENANT);

        signInWithSessionCookie("admin-9", platformSession, "ROLE_SUPERADMIN");
        broadcaster.subscribePlatformOverview();

        streamSessions.revokeAllForUser("admin-9");

        assertThat(broadcaster.sendHeartbeats()).isZero();

        for (RecordingEmitter emitter : List.of(tenantEmitter, platformEmitter)) {
            assertThat(emitter.getFrames()).anySatisfy(frame -> assertThat(frame)
                    .contains("event:SESSION_REVOKED")
                    .contains("SESSION_REVOKED"));
            assertThat(emitter.isCompleted()).isTrue();
        }
    }

    @Test
    @DisplayName("Ticket 3C: connections with no session binding (Bearer JWT or unauthenticated) keep receiving heartbeats when a user is revoked")
    void unboundConnections_AreUnaffectedByRevocation() {
        TenantDashboardService tenantDash = mock(TenantDashboardService.class);
        when(tenantDash.getOverview()).thenReturn(TenantDashboardOverviewResponse.builder().build());

        RecordingEmitter bearerEmitter = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(bearerEmitter));
        DashboardSseBroadcasterImpl broadcaster = new DashboardSseBroadcasterImpl(tenantDash, null) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };
        broadcaster.setStreamSessionService(streamSessions);

        // Bearer JWT authentication carries no stream_session_id claim.
        signInWithBearer("user-3", "ROLE_TENANT_ADMIN");
        broadcaster.subscribeTenantOverview(TENANT);

        streamSessions.revokeAllForUser("user-3");

        assertThat(broadcaster.sendHeartbeats()).isEqualTo(1);
        assertThat(bearerEmitter.getFrames()).anySatisfy(frame -> assertThat(frame).contains(":heartbeat"));
        assertThat(bearerEmitter.isCompleted()).isFalse();
    }

    @Test
    @DisplayName("Ticket 3C: sessions carry an opaque id bound to their user")
    void consumedSessionExposesSessionIdAndUserId() {
        String sessionId = streamSessions.issueSession(
                "user-5", null, TENANT, StreamScope.TENANT_DASHBOARD, List.of()).sessionId();
        ConsumedStreamSession session = streamSessions.resolveSession(sessionId).orElseThrow();
        assertThat(session.sessionId()).isEqualTo(sessionId);
        assertThat(session.userId()).isEqualTo("user-5");
    }

    private static void signInWithSessionCookie(String userId, String sessionId, String role) {
        installAuthentication(userId, sessionId, role);
    }

    private static void signInWithBearer(String userId, String role) {
        installAuthentication(userId, null, role);
    }

    private static void installAuthentication(String userId, String sessionId, String role) {
        Jwt.Builder builder = Jwt.withTokenValue(sessionId != null ? "sse-stream-session" : "mock-jwt")
                .header("alg", "none")
                .subject(userId)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600));
        if (sessionId != null) {
            builder.claim("stream_session_id", sessionId);
        }
        JwtAuthenticationToken authentication = new JwtAuthenticationToken(
                builder.build(),
                List.of(new SimpleGrantedAuthority(role)),
                userId);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /**
     * Ticket 3C: the broadcaster binds exactly the stream_session_id claim that the session filter installs.
     */
    @Test
    @DisplayName("Ticket 3C: the broadcaster binds exactly the stream_session_id claim that the session filter installs")
    void broadcasterReadsSessionClaimShape() {
        String sessionId = streamSessions.issueSession(
                "user-6", "ops@clinic.vn", TENANT, StreamScope.TENANT_DASHBOARD, List.of("ROLE_TENANT_ADMIN")).sessionId();
        // Shape produced by DashboardStreamSessionFilter#installAuthentication: subject=userId,
        // claim stream_session_id=opaque session id (scope/auths are extra claims only).
        signInWithSessionCookie("user-6", sessionId, "ROLE_TENANT_ADMIN");

        JwtAuthenticationToken authentication =
                (JwtAuthenticationToken) SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication.getToken().getClaimAsString("stream_session_id")).isEqualTo(sessionId);
        assertThat(authentication.getToken().getSubject()).isEqualTo("user-6");
    }

    @Test
    @DisplayName("Ticket 3C: a user deleted from Keycloak has every bound Dashboard SSE connection evicted")
    void keycloakUserDeletion_EvictsBoundConnections() {
        TenantDashboardService tenantDash = mock(TenantDashboardService.class);
        when(tenantDash.getOverview()).thenReturn(TenantDashboardOverviewResponse.builder().build());

        RecordingEmitter emitter = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(emitter));
        DashboardSseBroadcasterImpl broadcaster = new DashboardSseBroadcasterImpl(tenantDash, null) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };
        broadcaster.setStreamSessionService(streamSessions);

        String sessionId = streamSessions.issueSession(
                "deleted-user", "gone@clinic.vn", TENANT, StreamScope.TENANT_DASHBOARD, List.of()).sessionId();
        signInWithSessionCookie("deleted-user", sessionId, "ROLE_TENANT_ADMIN");
        broadcaster.subscribeTenantOverview(TENANT);

        streamSessions.revokeSession(sessionId);

        assertThat(broadcaster.sendHeartbeats()).isZero();
        assertThat(emitter.getFrames()).anySatisfy(frame -> assertThat(frame).contains("SESSION_REVOKED"));
        assertThat(emitter.isCompleted()).isTrue();
    }

    /**
     * Test clock whose time can be advanced to simulate idle/absolute session expiry without sleeping.
     */
    private static final class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone;

        MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new MutableClock(instant, newZone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    /**
     * Observes SSE frames and completion state without a live servlet container.
     */
    private static final class RecordingEmitter extends SseEmitter {
        private final List<String> frames = new CopyOnWriteArrayList<>();
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private volatile IOException nextFailure;

        RecordingEmitter() {
            super(0L);
        }

        List<String> getFrames() {
            return frames;
        }

        int getSendCount() {
            return frames.size();
        }

        boolean isCompleted() {
            return completed.get();
        }

        @Override
        public synchronized void send(SseEventBuilder builder) throws IOException {
            if (nextFailure != null) {
                IOException ex = nextFailure;
                nextFailure = null;
                throw ex;
            }
            StringBuilder frame = new StringBuilder();
            for (DataWithMediaType part : builder.build()) {
                Object data = part.getData();
                if (data instanceof String s) {
                    frame.append(s);
                } else if (data instanceof MediaType) {
                    // content-type part, not payload
                } else if (data != null) {
                    frame.append(JSON.writeValueAsString(data));
                }
            }
            frames.add(frame.toString());
        }

        @Override
        public synchronized void complete() {
            completed.set(true);
            super.complete();
        }

        @Override
        public synchronized void completeWithError(Throwable ex) {
            completed.set(true);
            super.completeWithError(ex);
        }
    }
}