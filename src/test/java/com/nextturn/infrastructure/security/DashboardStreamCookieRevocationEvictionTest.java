package com.nextturn.infrastructure.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextturn.dto.dashboard.TenantDashboardOverviewResponse;
import com.nextturn.infrastructure.security.filter.DashboardStreamSessionFilter;
import com.nextturn.infrastructure.security.filter.StreamSessionCookie;
import com.nextturn.service.dashboard.DashboardStreamTokenService.StreamScope;
import com.nextturn.service.dashboard.TenantDashboardService;
import com.nextturn.service.dashboard.impl.DashboardSseBroadcasterImpl;
import com.nextturn.service.dashboard.impl.DashboardStreamSessionServiceImpl;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Ticket 3C end-to-end (minus the servlet container): a browser {@code EventSource} authenticated only by
 * the {@code nt_stream_session} cookie is bound to its session, and is evicted with
 * {@code error}/{@code SESSION_REVOKED} on the very next heartbeat after logout revokes the user.
 */
class DashboardStreamCookieRevocationEvictionTest {

    private static final String TENANT = "clinic-alpha";
    private static final String TENANT_STREAM_URI = "/api/v1/dashboard/overview/stream";

    private final DashboardStreamSessionServiceImpl streamSessions =
            new DashboardStreamSessionServiceImpl(null, new ObjectMapper().findAndRegisterModules(), null, 28_800L);

    @BeforeEach
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Ticket 3C: a cookie-authenticated SSE connection is evicted on the next heartbeat once its user logs out")
    void cookieConnectionIsEvictedAfterUserRevocation() throws Exception {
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
                "admin-42", "admin@clinic.vn", TENANT, StreamScope.TENANT_DASHBOARD,
                List.of("ROLE_TENANT_ADMIN")).sessionId();

        // The production filter authenticates the cookie handshake and installs subject + stream_session_id.
        DashboardStreamSessionFilter filter = new DashboardStreamSessionFilter(streamSessions, null, new ObjectMapper());
        MockHttpServletRequest handshake = new MockHttpServletRequest("GET", TENANT_STREAM_URI);
        handshake.setRequestURI(TENANT_STREAM_URI);
        handshake.setCookies(new Cookie(StreamSessionCookie.TENANT.cookieName(), sessionId));
        AtomicBoolean authenticated = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> authenticated.set(SecurityContextHolder.getContext().getAuthentication() != null);
        filter.doFilter(handshake, new MockHttpServletResponse(), chain);
        assertThat(authenticated.get()).as("cookie handshake authenticates the stream read").isTrue();

        broadcaster.subscribeTenantOverview(TENANT);
        assertThat(emitter.getSendCount()).isEqualTo(1);

        // Logout (TenantAuthServiceImpl) tombstones the user while the SecurityContext still holds them.
        streamSessions.revokeAllForUser("admin-42");

        assertThat(broadcaster.sendHeartbeats()).isZero();
        assertThat(emitter.getFrames()).anySatisfy(frame -> assertThat(frame)
                .contains("event:SESSION_REVOKED")
                .contains("AUTH_023")
                .contains("SESSION_REVOKED"));
        assertThat(emitter.isCompleted()).isTrue();
    }

    private static final class RecordingEmitter extends SseEmitter {
        private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

        private final List<String> frames = new CopyOnWriteArrayList<>();
        private final AtomicBoolean completed = new AtomicBoolean(false);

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
        public synchronized void send(SseEventBuilder builder) {
            StringBuilder frame = new StringBuilder();
            for (DataWithMediaType part : builder.build()) {
                Object data = part.getData();
                if (data instanceof String s) {
                    frame.append(s);
                } else if (data != null && !(data instanceof MediaType)) {
                    try {
                        frame.append(JSON.writeValueAsString(data));
                    } catch (JsonProcessingException ex) {
                        frame.append(data);
                    }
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