package com.nextturn.infrastructure.sse;

import com.nextturn.infrastructure.sse.SseEventReplayBuffer.BufferedEvent;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer.ReplayPlan;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class SseEventReplayBufferTest {

    private static final Pattern CONTRACT_ID_PATTERN = Pattern.compile("^([a-f0-9]+)\\.(\\d+)$");

    @Test
    @DisplayName("Snapshot and concurrent 1,000 live events allocate unique <bootId>.<seq> IDs")
    void snapshotAndLiveEventsAllocateMonotonicDotIds() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        SseReplayMemoryTracker tracker = new SseReplayMemoryTracker();
        assertThat(tracker.getMaxTotalBytes()).isEqualTo(256L * 1024L * 1024L);

        SseEventReplayBuffer<String> buffer = new SseEventReplayBuffer<>(
                2000, Duration.ofMinutes(10), clock, tracker
        );
        BufferedEvent<String> snap1 = buffer.allocateSnapshot("lobby:tenant-a:2026-12-01");
        BufferedEvent<String> snap2 = buffer.allocateSnapshot("lobby:tenant-a:2026-12-01");
        assertThat(snap1.sequence()).isEqualTo(1L);
        assertThat(snap2.sequence()).isEqualTo(2L);
        assertThat(snap1.eventId()).isEqualTo(buffer.getBootId() + ".1");

        int threadCount = 8;
        int eventsPerThread = 125;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<List<BufferedEvent<String>>>> futures = new ArrayList<>();
        for (int t = 0; t < threadCount; t++) {
            final int workerId = t;
            futures.add(pool.submit(() -> {
                startLatch.await();
                List<BufferedEvent<String>> local = new ArrayList<>(eventsPerThread);
                for (int i = 0; i < eventsPerThread; i++) {
                    local.add(buffer.record("lobby:tenant-a:2026-12-01", "TICKET_CALLED", "w" + workerId + "-" + i));
                }
                return local;
            }));
        }
        startLatch.countDown();

        Set<Long> seenSequences = new HashSet<>();
        Set<String> seenIds = new HashSet<>();
        for (Future<List<BufferedEvent<String>>> f : futures) {
            for (BufferedEvent<String> ev : f.get()) {
                Matcher matcher = CONTRACT_ID_PATTERN.matcher(ev.eventId());
                assertThat(matcher.matches()).isTrue();
                assertThat(matcher.group(1)).isEqualTo(buffer.getBootId());
                assertThat(Long.parseLong(matcher.group(2))).isEqualTo(ev.sequence());
                seenSequences.add(ev.sequence());
                seenIds.add(ev.eventId());
            }
        }
        pool.shutdown();

        assertThat(seenSequences).hasSize(1000);
        assertThat(seenIds).hasSize(1000);
        assertThat(seenSequences).doesNotContain(snap1.sequence(), snap2.sequence());
        List<Long> sorted = new ArrayList<>(seenSequences);
        Collections.sort(sorted);
        assertThat(sorted.getFirst()).isEqualTo(3L);
        assertThat(sorted.getLast()).isEqualTo(1002L);
    }

    @Test
    @DisplayName("Contiguous reconnect supports 0 missed, 50 missed, and intervening snapshot allocations")
    void contiguousReplaySupportsZeroAndFiftyMissedEvents() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        SseEventReplayBuffer<String> buffer = new SseEventReplayBuffer<>(
                100, Duration.ofMinutes(10), clock, new SseReplayMemoryTracker()
        );
        String channel = "ticket:t-1";

        BufferedEvent<String> clientSnap = buffer.allocateSnapshot(channel);
        ReplayPlan<String> zeroMissed = buffer.planSubscription(channel, clientSnap.eventId());
        assertThat(zeroMissed.contiguous()).isTrue();
        assertThat(zeroMissed.resetReason()).isNull();
        assertThat(zeroMissed.events()).isEmpty();

        // Another client connects and allocates a snapshot ID between events — must NOT break contiguity
        buffer.allocateSnapshot(channel);

        for (int i = 1; i <= 50; i++) {
            buffer.record(channel, "TICKET_CALLED", "ev-" + i);
        }

        ReplayPlan<String> fiftyMissed = buffer.planSubscription(channel, clientSnap.eventId());
        assertThat(fiftyMissed.contiguous()).isTrue();
        assertThat(fiftyMissed.events()).hasSize(50);
        assertThat(fiftyMissed.events().getFirst().payload()).isEqualTo("ev-1");
        assertThat(fiftyMissed.events().getLast().payload()).isEqualTo("ev-50");
    }

    @Test
    @DisplayName("Detects REPLAY_GAP past 100 events or TTL (10m Lobby / 5m Dashboard), and SERVER_RESTART on foreign bootId")
    void replayGapAndServerRestartReasons() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        SseEventReplayBuffer<String> lobbyBuffer = new SseEventReplayBuffer<>(
                100, Duration.ofMinutes(10), clock, new SseReplayMemoryTracker()
        );
        SseEventReplayBuffer<String> dashboardBuffer = new SseEventReplayBuffer<>(
                100, Duration.ofMinutes(5), clock, new SseReplayMemoryTracker()
        );

        BufferedEvent<String> cursor = lobbyBuffer.allocateSnapshot("lobby:shop-a");
        for (int i = 0; i < 101; i++) {
            lobbyBuffer.record("lobby:shop-a", "TICKET_CALLED", "m-" + i);
        }
        ReplayPlan<String> overflowPlan = lobbyBuffer.planSubscription("lobby:shop-a", cursor.eventId());
        assertThat(overflowPlan.contiguous()).isFalse();
        assertThat(overflowPlan.resetReason()).isEqualTo(SseResetReason.REPLAY_GAP);

        BufferedEvent<String> dashCursor = dashboardBuffer.allocateSnapshot("shop-a");
        dashboardBuffer.record("shop-a", "TICKET_ISSUED", "d-1");
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));

        ReplayPlan<String> ttlExpiredPlan = dashboardBuffer.planSubscription("shop-a", dashCursor.eventId());
        assertThat(ttlExpiredPlan.contiguous()).isFalse();
        assertThat(ttlExpiredPlan.resetReason()).isEqualTo(SseResetReason.REPLAY_GAP);

        ReplayPlan<String> restartPlan = lobbyBuffer.planSubscription("lobby:shop-a", "oldboot9.5");
        assertThat(restartPlan.contiguous()).isFalse();
        assertThat(restartPlan.resetReason()).isEqualTo(SseResetReason.SERVER_RESTART);
    }

    @Test
    @DisplayName("Memory budget evicts oldest channels first and returns CHANNEL_EVICTED")
    void memoryBudgetEvictsOldestChannelsFirst() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        SseReplayMemoryTracker tracker = new SseReplayMemoryTracker(4096L);
        SseEventReplayBuffer<String> buffer = new SseEventReplayBuffer<>(
                100, Duration.ofMinutes(10), clock, tracker
        );

        String largePayload = "X".repeat(1200);
        BufferedEvent<String> oldCursor = buffer.record("ch-old", "TICKET_CALLED", largePayload);
        clock.advance(Duration.ofSeconds(10));
        buffer.record("ch-mid", "TICKET_CALLED", largePayload);
        clock.advance(Duration.ofSeconds(10));
        BufferedEvent<String> newCursor = buffer.record("ch-new", "TICKET_CALLED", largePayload);
        clock.advance(Duration.ofSeconds(1));
        buffer.record("ch-newest", "TICKET_CALLED", largePayload);

        assertThat(tracker.getTotalEstimatedBytes()).isLessThanOrEqualTo(4096L);
        assertThat(buffer.hasChannel("ch-old")).isFalse();
        assertThat(buffer.hasChannel("ch-newest")).isTrue();

        ReplayPlan<String> evictedPlan = buffer.planSubscription("ch-old", oldCursor.eventId());
        assertThat(evictedPlan.contiguous()).isFalse();
        assertThat(evictedPlan.resetReason()).isEqualTo(SseResetReason.CHANNEL_EVICTED);

        ReplayPlan<String> recentPlan = buffer.planSubscription("ch-new", newCursor.eventId());
        if (buffer.hasChannel("ch-new")) {
            assertThat(recentPlan.contiguous()).isTrue();
        }
    }

    static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
