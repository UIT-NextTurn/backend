package com.nextturn.infrastructure.sse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class SseHeartbeatExecutorTest {

    @Test
    @DisplayName("A stalled heartbeat does not block healthy peers within the await budget")
    void stalledHeartbeatDoesNotBlockHealthyPeers() throws Exception {
        SseHeartbeatExecutor executor = SseHeartbeatExecutor.forTests(4, 1500L);
        CountDownLatch releaseStall = new CountDownLatch(1);
        CountDownLatch healthyDelivered = new CountDownLatch(2);

        List<Runnable> actions = new ArrayList<>();
        actions.add(() -> {
            // Simulate a wedged socket that blocks far past the await budget.
            try {
                releaseStall.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        actions.add(() -> healthyDelivered.countDown());
        actions.add(() -> healthyDelivered.countDown());

        long start = System.nanoTime();
        int completed = executor.sendAll(actions);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        try {
            assertThat(healthyDelivered.await(100, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(completed).isGreaterThanOrEqualTo(2);
            assertThat(elapsedMs).isLessThan(4000L);
        } finally {
            releaseStall.countDown();
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("All heartbeat actions run in parallel across distinct threads")
    void heartbeatsRunInParallel() {
        SseHeartbeatExecutor executor = SseHeartbeatExecutor.forTests(4, 3000L);
        CountDownLatch allEntered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        List<String> threadNames = new CopyOnWriteArrayList<>();
        AtomicBoolean timedOut = new AtomicBoolean(false);

        List<Runnable> actions = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            actions.add(() -> {
                threadNames.add(Thread.currentThread().getName());
                allEntered.countDown();
                try {
                    if (!release.await(3, TimeUnit.SECONDS)) {
                        timedOut.set(true);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        try {
            // Release once all four are concurrently in flight; serial execution would time out.
            Thread releaser = new Thread(() -> {
                try {
                    if (allEntered.await(2, TimeUnit.SECONDS)) {
                        release.countDown();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            releaser.setDaemon(true);
            releaser.start();

            int completed = executor.sendAll(actions);

            assertThat(timedOut.get()).isFalse();
            assertThat(completed).isEqualTo(4);
            assertThat(threadNames).allMatch(name -> name.startsWith("sse-heartbeat-"));
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("Empty or null heartbeat batches are no-ops")
    void emptyBatch() {
        SseHeartbeatExecutor executor = SseHeartbeatExecutor.forTests(2, 1000L);
        try {
            assertThat(executor.sendAll(List.of())).isZero();
            assertThat(executor.sendAll(null)).isZero();
        } finally {
            executor.shutdown();
        }
    }
}