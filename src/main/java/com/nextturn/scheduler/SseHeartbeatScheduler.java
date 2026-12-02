package com.nextturn.scheduler;

import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.infrastructure.sse.SseHeartbeatExecutor;
import com.nextturn.service.dashboard.DashboardSseBroadcaster;
import com.nextturn.service.queue.TenantLobbySseBroadcaster;
import com.nextturn.service.ticket.TenantTicketSseBroadcaster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Periodic SSE heartbeat scheduler emitting comment keepalives ({@code :heartbeat}) every 20 seconds
 * across all active Lobby, Ticket, and Dashboard SSE broadcasters so proxies keep idle streams alive
 * and dead peers are evicted promptly without an artificial 30-minute timeout.
 * <p>
 * Each broadcaster's heartbeat batch is dispatched on a small parallel pool (A9) so a stalled socket
 * in one channel cannot delay keepalives to the others.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "nextturn.sse.heartbeat.enabled", havingValue = "true", matchIfMissing = true)
public class SseHeartbeatScheduler {

    private static final Logger log = LoggerFactory.getLogger(SseHeartbeatScheduler.class);

    private final TenantLobbySseBroadcaster lobbySseBroadcaster;
    private final TenantTicketSseBroadcaster ticketSseBroadcaster;
    private final DashboardSseBroadcaster dashboardSseBroadcaster;
    private final SseHeartbeatExecutor heartbeatExecutor;

    @Autowired
    public SseHeartbeatScheduler(
            @Autowired(required = false) TenantLobbySseBroadcaster lobbySseBroadcaster,
            @Autowired(required = false) TenantTicketSseBroadcaster ticketSseBroadcaster,
            @Autowired(required = false) DashboardSseBroadcaster dashboardSseBroadcaster,
            @Autowired(required = false) SseHeartbeatExecutor heartbeatExecutor
    ) {
        this.lobbySseBroadcaster = lobbySseBroadcaster;
        this.ticketSseBroadcaster = ticketSseBroadcaster;
        this.dashboardSseBroadcaster = dashboardSseBroadcaster;
        this.heartbeatExecutor = heartbeatExecutor;
    }

    /**
     * Convenience constructor preserving the original three-argument signature for tests/callers that
     * do not supply a heartbeat executor (sequential fallback).
     */
    public SseHeartbeatScheduler(
            TenantLobbySseBroadcaster lobbySseBroadcaster,
            TenantTicketSseBroadcaster ticketSseBroadcaster,
            DashboardSseBroadcaster dashboardSseBroadcaster
    ) {
        this(lobbySseBroadcaster, ticketSseBroadcaster, dashboardSseBroadcaster, null);
    }

    @Scheduled(fixedRateString = "${nextturn.sse.heartbeat.interval-ms:20000}")
    public void emitHeartbeats() {
        List<Runnable> tasks = new ArrayList<>(3);
        tasks.add(() -> runSafe("lobby", () -> {
            if (lobbySseBroadcaster != null) {
                lobbySseBroadcaster.sendHeartbeats();
            }
        }));
        tasks.add(() -> runSafe("ticket", () -> {
            if (ticketSseBroadcaster != null) {
                ticketSseBroadcaster.sendHeartbeats();
            }
        }));
        tasks.add(() -> runSafe("dashboard", () -> {
            if (dashboardSseBroadcaster != null) {
                dashboardSseBroadcaster.sendHeartbeats();
            }
        }));

        if (heartbeatExecutor != null) {
            heartbeatExecutor.sendAll(tasks);
            return;
        }
        tasks.forEach(Runnable::run);
    }

    private void runSafe(String channel, Runnable action) {
        try {
            action.run();
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.SYSTEM, "sse_heartbeat_tick")
                    .outcome(LogOutcome.DEGRADED)
                    .field("channel", channel)
                    .cause(ex)
                    .emit();
        }
    }
}