package com.nextturn.infrastructure.sse;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Small bounded executor fanning SSE heartbeat writes out in parallel so a single stalled socket can
 * never block keepalives to healthy peers (A9). Each heartbeat tick submits one task per emitter and
 * waits at most {@link #getAwaitTimeoutMs()} for the batch, so a wedged write is deprioritized on the
 * next tick instead of stalling the scheduler thread.
 */
@Component
public class SseHeartbeatExecutor {

    private static final Logger log = LoggerFactory.getLogger(SseHeartbeatExecutor.class);
    public static final int DEFAULT_PARALLELISM = 8;

    private final int parallelism;
    private final long awaitTimeoutMs;
    private final ExecutorService executor;
    private final AtomicInteger inFlight = new AtomicInteger(0);

    @Autowired
    public SseHeartbeatExecutor(
            @Value("${nextturn.sse.heartbeat.parallelism:8}") int parallelism,
            @Value("${nextturn.sse.heartbeat.await-timeout-ms:5000}") long awaitTimeoutMs
    ) {
        this(buildExecutor(parallelism), parallelism, awaitTimeoutMs);
    }

    /**
     * Factory for tests and manual wiring with explicit parallelism/await budget.
     */
    public static SseHeartbeatExecutor forTests(int parallelism, long awaitTimeoutMs) {
        return new SseHeartbeatExecutor(buildExecutor(parallelism), parallelism, awaitTimeoutMs);
    }

    private SseHeartbeatExecutor(ExecutorService executor, int parallelism, long awaitTimeoutMs) {
        this.parallelism = Math.max(1, parallelism);
        this.awaitTimeoutMs = Math.max(100L, awaitTimeoutMs);
        this.executor = executor;
    }

    private static ExecutorService buildExecutor(int parallelism) {
        final AtomicInteger threadCounter = new AtomicInteger(0);
        return Executors.newFixedThreadPool(Math.max(1, parallelism), runnable -> {
            Thread thread = new Thread(runnable, "sse-heartbeat-" + threadCounter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Runs all supplied heartbeat actions in parallel and waits (bounded) for completion.
     *
     * @return the number of actions that completed without throwing
     */
    public int sendAll(List<Runnable> heartbeatActions) {
        if (heartbeatActions == null || heartbeatActions.isEmpty()) {
            return 0;
        }
        List<Future<?>> futures = new ArrayList<>(heartbeatActions.size());
        for (Runnable action : heartbeatActions) {
            if (action == null) {
                continue;
            }
            inFlight.incrementAndGet();
            try {
                futures.add(executor.submit(() -> {
                    try {
                        action.run();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                }));
            } catch (RuntimeException ex) {
                inFlight.decrementAndGet();
                log.debug("[SSE] heartbeat submit rejected: {}", ex.getMessage());
            }
        }
        int completed = 0;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(awaitTimeoutMs);
        for (Future<?> future : futures) {
            long remaining = deadline - System.nanoTime();
            try {
                future.get(Math.max(0L, remaining), TimeUnit.NANOSECONDS);
                completed++;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception stuckOrFailed) {
                // A stalled/failed heartbeat is not counted; it will be evicted by its own write guard.
                log.debug("[SSE] heartbeat did not complete within budget: {}", stuckOrFailed.toString());
            }
        }
        return completed;
    }

    public int getInFlightCount() {
        return Math.max(0, inFlight.get());
    }

    public int getParallelism() {
        return parallelism;
    }

    public long getAwaitTimeoutMs() {
        return awaitTimeoutMs;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}