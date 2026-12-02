package com.nextturn.infrastructure.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.nextturn.controller.dashboard.PlatformDashboardController;
import com.nextturn.controller.dashboard.TenantDashboardController;
import com.nextturn.controller.queue.PublicLobbyQueueController;
import com.nextturn.controller.ticket.PublicTicketController;
import com.nextturn.dto.dashboard.PlatformDashboardOverviewResponse;
import com.nextturn.dto.dashboard.TenantDashboardOverviewResponse;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.enums.TicketStatus;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.dashboard.DashboardExportService;
import com.nextturn.service.dashboard.DashboardSseBroadcaster;
import com.nextturn.service.dashboard.PlatformDashboardService;
import com.nextturn.service.dashboard.TenantDashboardService;
import com.nextturn.service.dashboard.impl.DashboardSseBroadcasterImpl;
import com.nextturn.service.queue.TenantQueueCallingService;
import com.nextturn.service.queue.impl.TenantLobbySseBroadcasterImpl;
import com.nextturn.service.ticket.TenantTicketQueryService;
import com.nextturn.service.ticket.TenantTicketService;
import com.nextturn.service.ticket.impl.TenantTicketSseBroadcasterImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SsePhase1ContractTest {

    private static final String TENANT = "shop-a";
    private static final String SERVICE_ID = "svc-1";
    private static final Pattern ID_PATTERN = Pattern.compile("(?m)^id:([^\n]+)$");

    @AfterEach
    void clearTenantContext() {
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("Ticket broadcaster retains updates during 0 subscribers for 10m and contiguous reconnect omits snapshot")
    void ticketZeroSubscriberRetentionAndTtlExpiry() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        LocalDate workDate = LocalDate.now(clock);

        TenantTicketQueryService queryService = mock(TenantTicketQueryService.class);
        TicketResponse waiting = TicketResponse.builder()
                .id("t-1").ticketCode("A-001").serviceId(SERVICE_ID).workDate(workDate)
                .status(TicketStatus.WAITING).peopleAheadCount(2L).queuePosition(3L).build();
        TicketResponse calling = TicketResponse.builder()
                .id("t-1").ticketCode("A-001").serviceId(SERVICE_ID).workDate(workDate)
                .status(TicketStatus.CALLING).counterLabel("Counter 1").peopleAheadCount(0L).queuePosition(0L).build();

        when(queryService.getTicketDetails("t-1")).thenReturn(waiting);
        when(queryService.getTicketDetailsBatch(eq(SERVICE_ID), eq(workDate), eq(Set.of("t-1"))))
                .thenReturn(Map.of("t-1", calling));

        RecordingEmitter first = new RecordingEmitter();
        RecordingEmitter reconnectWithinWindow = new RecordingEmitter();
        RecordingEmitter reconnectAfterTtl = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(first, reconnectWithinWindow, reconnectAfterTtl));

        TenantTicketSseBroadcasterImpl broadcaster = new TenantTicketSseBroadcasterImpl(
                queryService, clock, new SseReplayMemoryTracker()
        ) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };

        broadcaster.subscribe(TENANT, "t-1");
        assertThat(first.rawFrames.getFirst())
                .contains("event:INITIAL_SNAPSHOT")
                .contains("COLD_START")
                .contains("retry:3000");
        String cursor1 = extractSseId(first.rawFrames.getFirst());

        // Drop active connection -> 0 subscribers
        first.failNextSend(new IOException("peer gone"));
        broadcaster.sendHeartbeats();
        assertThat(first.completed.get()).isTrue();

        // Update occurs while 0 subscribers connected
        clock.advance(Duration.ofMinutes(3));
        broadcaster.broadcastQueueUpdate(TENANT, SERVICE_ID, workDate, "TICKET_CALLED");

        // Reconnect within 10m -> contiguous missed update only (no leading snapshot)
        broadcaster.subscribe(TENANT, "t-1", cursor1);
        assertThat(reconnectWithinWindow.rawFrames).hasSize(1);
        assertThat(reconnectWithinWindow.rawFrames.getFirst())
                .contains("retry:3000")
                .contains("event:TICKET_CALLED")
                .contains("Counter 1")
                .doesNotContain("INITIAL_SNAPSHOT");

        // Advance past 10m TTL -> REPLAY_GAP snapshot
        clock.advance(Duration.ofMinutes(11));
        broadcaster.subscribe(TENANT, "t-1", cursor1);
        assertThat(reconnectAfterTtl.rawFrames).hasSize(1);
        assertThat(reconnectAfterTtl.rawFrames.getFirst())
                .contains("event:INITIAL_SNAPSHOT")
                .contains("REPLAY_GAP");
    }

    @Test
    @DisplayName("Dashboard broadcasters retain 0-subscriber updates for 5m and expire cleanly past 5m")
    void dashboardZeroSubscriberRetentionAnd5mExpiry() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        TenantDashboardService tenantDash = mock(TenantDashboardService.class);
        PlatformDashboardService platformDash = mock(PlatformDashboardService.class);
        when(tenantDash.getOverview()).thenReturn(TenantDashboardOverviewResponse.builder().build());
        when(platformDash.getPlatformOverview(7)).thenReturn(PlatformDashboardOverviewResponse.builder().build());

        RecordingEmitter t1 = new RecordingEmitter();
        RecordingEmitter t2 = new RecordingEmitter();
        RecordingEmitter t3 = new RecordingEmitter();
        RecordingEmitter p1 = new RecordingEmitter();
        RecordingEmitter p2 = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(t1, t2, t3, p1, p2));

        DashboardSseBroadcasterImpl broadcaster = new DashboardSseBroadcasterImpl(
                tenantDash, platformDash, clock, new SseReplayMemoryTracker()
        ) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };

        broadcaster.subscribeTenantOverview(TENANT);
        String tCursor = extractSseId(t1.rawFrames.getFirst());
        t1.failNextSend(new IOException("closed"));
        broadcaster.sendHeartbeats();

        clock.advance(Duration.ofMinutes(2));
        broadcaster.broadcastTenantOverviewUpdate(TENANT, "TICKET_ISSUED");

        broadcaster.subscribeTenantOverview(TENANT, tCursor);
        assertThat(t2.rawFrames).hasSize(1);
        assertThat(t2.rawFrames.getFirst())
                .contains("event:TICKET_ISSUED")
                .contains("retry:3000")
                .doesNotContain("INITIAL_SNAPSHOT");

        clock.advance(Duration.ofMinutes(6));
        broadcaster.subscribeTenantOverview(TENANT, tCursor);
        assertThat(t3.rawFrames.getFirst())
                .contains("event:INITIAL_SNAPSHOT")
                .contains("REPLAY_GAP");

        broadcaster.subscribePlatformOverview();
        String pCursor = extractSseId(p1.rawFrames.getFirst());
        p1.failNextSend(new IOException("closed"));
        broadcaster.sendHeartbeats();

        clock.advance(Duration.ofMinutes(2));
        broadcaster.broadcastPlatformOverviewUpdate("TENANT_CREATED");

        broadcaster.subscribePlatformOverview(pCursor);
        assertThat(p2.rawFrames).hasSize(1);
        assertThat(p2.rawFrames.getFirst())
                .contains("event:TENANT_CREATED")
                .doesNotContain("INITIAL_SNAPSHOT");
    }

    @Test
    @DisplayName("Lobby broadcaster emits WORK_DATE_ROLLOVER on connected midnight crossing and cross-date reconnect")
    void lobbyWorkDateRolloverConnectedAndReconnect() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T23:59:50Z"));
        TenantQueueTicketRepository repo = mock(TenantQueueTicketRepository.class);
        when(repo.findActiveLobbyTicketsByWorkDate(any())).thenReturn(List.of());

        RecordingEmitter connectedTv = new RecordingEmitter();
        RecordingEmitter reconnectingTv = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(connectedTv, reconnectingTv));

        TenantLobbySseBroadcasterImpl broadcaster = new TenantLobbySseBroadcasterImpl(
                repo, null, clock, new SseReplayMemoryTracker()
        ) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };

        // Day 1 initial subscription
        broadcaster.subscribe(TENANT);
        assertThat(connectedTv.rawFrames.getFirst())
                .contains("event:INITIAL_DISPLAY")
                .contains("COLD_START");
        String day1Cursor = extractSseId(connectedTv.rawFrames.getFirst());

        // Advance across UTC midnight while connected -> heartbeat triggers WORK_DATE_ROLLOVER frame
        clock.advance(Duration.ofSeconds(20));
        broadcaster.sendHeartbeats();
        assertThat(connectedTv.rawFrames.size()).isGreaterThanOrEqualTo(2);
        assertThat(connectedTv.rawFrames.get(1))
                .contains("event:INITIAL_DISPLAY")
                .contains("WORK_DATE_ROLLOVER")
                .contains("2026-12-02");

        // Reconnect with Day 1 cursor on Day 2 (within retention window) -> WORK_DATE_ROLLOVER reset
        broadcaster.subscribe(TENANT, day1Cursor);
        assertThat(reconnectingTv.rawFrames.getFirst())
                .contains("event:INITIAL_DISPLAY")
                .contains("WORK_DATE_ROLLOVER")
                .contains("2026-12-02");
    }

    @Test
    @DisplayName("Ticket terminal transition completes active emitters and returns null (204 No Content) on subsequent subscribe")
    void ticketTerminalClosesStreamAndSubsequentSubscribeReturnsNull() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        LocalDate workDate = LocalDate.now(clock);

        TenantTicketQueryService queryService = mock(TenantTicketQueryService.class);
        TicketResponse serving = TicketResponse.builder()
                .id("t-term").ticketCode("A-099").serviceId(SERVICE_ID).workDate(workDate)
                .status(TicketStatus.SERVING).build();
        TicketResponse completed = TicketResponse.builder()
                .id("t-term").ticketCode("A-099").serviceId(SERVICE_ID).workDate(workDate)
                .status(TicketStatus.COMPLETED).feedbackToken("fb-1").build();

        when(queryService.getTicketDetails("t-term")).thenReturn(serving, completed, completed);
        when(queryService.getTicketDetailsBatch(eq(SERVICE_ID), eq(workDate), eq(Set.of("t-term"))))
                .thenReturn(Map.of("t-term", completed));

        TenantSseConnectionLimiter limiter = new TenantSseConnectionLimiter(1, 5, 10);
        RecordingEmitter liveEmitter = new RecordingEmitter();
        RecordingEmitter replayTerminalEmitter = new RecordingEmitter();
        Queue<SseEmitter> queue = new ArrayDeque<>(List.of(liveEmitter, replayTerminalEmitter));

        TenantTicketSseBroadcasterImpl broadcaster = new TenantTicketSseBroadcasterImpl(
                queryService, clock, new SseReplayMemoryTracker()
        ) {
            @Override
            protected SseEmitter createEmitter() {
                return queue.remove();
            }
        };
        broadcaster.setConnectionLimiter(limiter);

        broadcaster.subscribe(TENANT, "t-term");
        String initialCursor = extractSseId(liveEmitter.rawFrames.getFirst());
        assertThat(limiter.getActiveCountForTenant(TENANT)).isEqualTo(1);

        // Ticket completes -> final event sent + emitter completed + slot released
        broadcaster.broadcastQueueUpdate(TENANT, SERVICE_ID, workDate, "TICKET_COMPLETED");
        assertThat(liveEmitter.rawFrames).hasSize(2);
        assertThat(liveEmitter.rawFrames.get(1)).contains("event:TICKET_COMPLETED");
        assertThat(liveEmitter.completed.get()).isTrue();
        assertThat(limiter.getActiveCountForTenant(TENANT)).isZero();

        // Subsequent cold subscribe returns null -> HTTP 204 No Content in controller
        SseEmitter coldAfterDone = broadcaster.subscribe(TENANT, "t-term");
        assertThat(coldAfterDone).isNull();
        assertThat(limiter.getActiveCountForTenant(TENANT)).isZero();

        // Reconnect that missed TICKET_COMPLETED replays final frame and immediately closes; slot still 0
        SseEmitter catchUp = broadcaster.subscribe(TENANT, "t-term", initialCursor);
        assertThat(catchUp).isSameAs(replayTerminalEmitter);
        assertThat(replayTerminalEmitter.rawFrames.getFirst()).contains("event:TICKET_COMPLETED");
        assertThat(replayTerminalEmitter.completed.get()).isTrue();
        assertThat(limiter.getActiveCountForTenant(TENANT)).isZero();
    }

    @Test
    @DisplayName("All 4 SSE controllers prefer Last-Event-ID header over query param and PublicTicketController returns 204 when null")
    void allFourControllersPreferLastEventIdHeaderAndReturn204OnTerminalTicket() throws Exception {
        TenantQueueCallingService queueService = mock(TenantQueueCallingService.class);
        TenantTicketService ticketService = mock(TenantTicketService.class);
        DashboardSseBroadcaster dashBroadcaster = mock(DashboardSseBroadcaster.class);
        TenantDashboardService tenantDashService = mock(TenantDashboardService.class);
        PlatformDashboardService platformDashService = mock(PlatformDashboardService.class);

        when(queueService.subscribeToLobbyDisplay(any())).thenReturn(completedEmitter());
        when(ticketService.subscribeToTicketStream(eq("A-024"), eq("header.9"))).thenReturn(completedEmitter());
        when(ticketService.subscribeToTicketStream(eq("A-024"), eq("query.2"))).thenReturn(completedEmitter());
        when(ticketService.subscribeToTicketStream(eq("A-DONE"))).thenReturn(null);
        when(dashBroadcaster.subscribeTenantOverview(any(), any())).thenReturn(completedEmitter());
        when(dashBroadcaster.subscribePlatformOverview(any())).thenReturn(completedEmitter());

        TenantDashboardController tenantDashController = new TenantDashboardController(
                tenantDashService,
                mock(DashboardExportService.class),
                dashBroadcaster
        );
        PlatformDashboardController platformDashController = new PlatformDashboardController(
                platformDashService,
                dashBroadcaster
        );

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                        new PublicLobbyQueueController(queueService),
                        new PublicTicketController(ticketService),
                        tenantDashController,
                        platformDashController
                )
                .addInterceptors(new SseResponseHeadersInterceptor())
                .build();

        // 1. Lobby: header wins over query; query used when header absent
        mockMvc.perform(get("/api/v1/public/queue/display/stream")
                        .param("tenantCode", TENANT)
                        .param("lastEventId", "query.2")
                        .header("Last-Event-ID", "header.9"))
                .andExpect(status().isOk());
        verify(queueService).subscribeToLobbyDisplay("header.9");

        mockMvc.perform(get("/api/v1/public/queue/display/stream")
                        .param("tenantCode", TENANT)
                        .param("lastEventId", "query.2"))
                .andExpect(status().isOk());
        verify(queueService).subscribeToLobbyDisplay("query.2");

        // 2. Public Ticket: header precedence + 204 No Content when terminal
        mockMvc.perform(get("/api/v1/public/tickets/A-024/stream")
                        .param("tenantCode", TENANT)
                        .param("lastEventId", "query.2")
                        .header("Last-Event-ID", "header.9"))
                .andExpect(status().isOk());
        verify(ticketService).subscribeToTicketStream("A-024", "header.9");

        mockMvc.perform(get("/api/v1/public/tickets/A-024/stream")
                        .param("tenantCode", TENANT)
                        .param("lastEventId", "query.2"))
                .andExpect(status().isOk());
        verify(ticketService).subscribeToTicketStream("A-024", "query.2");

        mockMvc.perform(get("/api/v1/public/tickets/A-DONE/stream")
                        .param("tenantCode", TENANT))
                .andExpect(status().isNoContent());

        // 3. Tenant Dashboard: header precedence
        mockMvc.perform(get("/api/v1/dashboard/overview/stream")
                        .header("X-Tenant-Code", TENANT)
                        .param("lastEventId", "query.2")
                        .header("Last-Event-ID", "header.9"))
                .andExpect(status().isOk());
        verify(dashBroadcaster).subscribeTenantOverview(TENANT, "header.9");

        mockMvc.perform(get("/api/v1/dashboard/overview/stream")
                        .header("X-Tenant-Code", TENANT)
                        .param("lastEventId", "query.2"))
                .andExpect(status().isOk());
        verify(dashBroadcaster).subscribeTenantOverview(TENANT, "query.2");

        // 4. Platform Dashboard: header precedence
        mockMvc.perform(get("/api/v1/central/dashboard/overview/stream")
                        .param("lastEventId", "query.2")
                        .header("Last-Event-ID", "header.9"))
                .andExpect(status().isOk());
        verify(dashBroadcaster).subscribePlatformOverview("header.9");

        mockMvc.perform(get("/api/v1/central/dashboard/overview/stream")
                        .param("lastEventId", "query.2"))
                .andExpect(status().isOk());
        verify(dashBroadcaster).subscribePlatformOverview("query.2");
    }

    private static SseEmitter completedEmitter() {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.complete();
        return emitter;
    }

    private static String extractSseId(String frame) {
        Matcher matcher = ID_PATTERN.matcher(frame);
        assertThat(matcher.find()).isTrue();
        return matcher.group(1).trim();
    }

    private static final class RecordingEmitter extends SseEmitter {
        private static final ObjectMapper JSON = new ObjectMapper()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        final List<String> rawFrames = new CopyOnWriteArrayList<>();
        final AtomicBoolean completed = new AtomicBoolean(false);
        final AtomicInteger sendCount = new AtomicInteger(0);
        private volatile IOException nextFailure;

        RecordingEmitter() {
            super(0L);
        }

        void failNextSend(IOException ex) {
            this.nextFailure = ex;
        }

        @Override
        public synchronized void send(SseEventBuilder builder) throws IOException {
            if (nextFailure != null) {
                IOException ex = nextFailure;
                nextFailure = null;
                throw ex;
            }
            sendCount.incrementAndGet();
            StringBuilder sb = new StringBuilder();
            for (var part : builder.build()) {
                Object data = part.getData();
                if (data instanceof String s) {
                    sb.append(s);
                } else if (data != null) {
                    sb.append(JSON.writeValueAsString(data));
                }
            }
            rawFrames.add(sb.toString());
        }

        @Override
        public void send(Object object, MediaType mediaType) throws IOException {
            send(SseEmitter.event().data(object, mediaType));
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

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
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
