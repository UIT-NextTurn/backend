package com.nextturn.scheduler;

import com.nextturn.infrastructure.sse.SseHeartbeatExecutor;
import com.nextturn.service.dashboard.DashboardSseBroadcaster;
import com.nextturn.service.queue.TenantLobbySseBroadcaster;
import com.nextturn.service.ticket.TenantTicketSseBroadcaster;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class SseHeartbeatSchedulerTest {

    @Test
    @DisplayName("A9: a stalled lobby broadcaster does not block ticket/dashboard heartbeat dispatch")
    void stalledBroadcasterDoesNotBlockOthers() {
        TenantLobbySseBroadcaster lobby = mock(TenantLobbySseBroadcaster.class);
        TenantTicketSseBroadcaster ticket = mock(TenantTicketSseBroadcaster.class);
        DashboardSseBroadcaster dashboard = mock(DashboardSseBroadcaster.class);

        CountDownLatch releaseStall = new CountDownLatch(1);
        CountDownLatch ticketRan = new CountDownLatch(1);
        CountDownLatch dashboardRan = new CountDownLatch(1);

        doAnswer(inv -> {
            try {
                releaseStall.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 0;
        }).when(lobby).sendHeartbeats();
        doAnswer(inv -> {
            ticketRan.countDown();
            return 0;
        }).when(ticket).sendHeartbeats();
        doAnswer(inv -> {
            dashboardRan.countDown();
            return 0;
        }).when(dashboard).sendHeartbeats();

        SseHeartbeatExecutor executor = SseHeartbeatExecutor.forTests(4, 1500L);
        SseHeartbeatScheduler scheduler = new SseHeartbeatScheduler(lobby, ticket, dashboard, executor);
        try {
            long start = System.nanoTime();
            scheduler.emitHeartbeats();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertThat(ticketRan.await(100, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(dashboardRan.await(100, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(elapsedMs).isLessThan(4000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            releaseStall.countDown();
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("Sequential fallback (no heartbeat executor) still delivers all channels and isolates failures")
    void sequentialFallbackIsolatedFailures() {
        TenantLobbySseBroadcaster lobby = mock(TenantLobbySseBroadcaster.class);
        TenantTicketSseBroadcaster ticket = mock(TenantTicketSseBroadcaster.class);
        DashboardSseBroadcaster dashboard = mock(DashboardSseBroadcaster.class);
        AtomicBoolean ticketContacted = new AtomicBoolean(false);

        doAnswer(inv -> {
            throw new RuntimeException("lobby down");
        }).when(lobby).sendHeartbeats();
        doAnswer(inv -> {
            ticketContacted.set(true);
            return 0;
        }).when(ticket).sendHeartbeats();
        doAnswer(inv -> 0).when(dashboard).sendHeartbeats();

        SseHeartbeatScheduler scheduler = new SseHeartbeatScheduler(lobby, ticket, dashboard);
        scheduler.emitHeartbeats();

        assertThat(ticketContacted.get()).isTrue();
    }

    @Test
    @DisplayName("Null broadcasters are tolerated")
    void nullBroadcasters() {
        SseHeartbeatScheduler scheduler = new SseHeartbeatScheduler(null, null, null);
        scheduler.emitHeartbeats();
        // no exception
        assertThat(true).isTrue();
    }
}