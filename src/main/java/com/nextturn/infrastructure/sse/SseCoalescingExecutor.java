package com.nextturn.infrastructure.sse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Executor decorator providing last-writer-wins <em>coalescing</em> for bounded SSE/queue fan-out pools.
 * <p>
 * Under normal load tasks are simply delegated. When the bounded pool saturates, instead of silently
 * dropping the task:
 * <ol>
 *     <li>The task is parked in a per-key pending slot; every later task for the same key overwrites
 *         the earlier one, so only the newest state (e.g. the latest queue snapshot) is eventually run;</li>
 *     <li>A single daemon drainer thread retries deliverance as capacity frees, so nothing is lost just
 *         because the pool was momentarily full.</li>
 * </ol>
 * The drainer is intentionally decoupled from the saturated pool (it never blocks on it), so a full
 * queue cannot deadlock the drain path.
 *
 * @see #wrap(ThreadPoolTaskExecutor, Function)
 */
public final class SseCoalescingExecutor implements Executor {

    private static final Logger log = LoggerFactory.getLogger(SseCoalescingExecutor.class);
    private static final long DEFAULT_DRAIN_INTERVAL_MS = 50L;

    public static final Object GLOBAL_KEY = "global";

    private final ThreadPoolTaskExecutor delegate;
    private final Function<Runnable, Object> keyExtractor;
    private final long drainIntervalMs;
    private static final int MAX_GAP_CHANNEL_ENTRIES = 100_000;

    private final ConcurrentHashMap<Object, Runnable> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Object, Long> gapAppliedByChannel = new ConcurrentHashMap<>();
    private final Object drainSignal = new Object();
    private final AtomicLong rejectedCount = new AtomicLong(0L);
    private final AtomicLong coalescedCount = new AtomicLong(0L);
    private final AtomicLong deliveryGapEpoch = new AtomicLong(0L);
    private final Thread drainer;
    private volatile boolean running = true;

    public SseCoalescingExecutor(ThreadPoolTaskExecutor delegate, Function<Runnable, Object> keyExtractor) {
        this(delegate, keyExtractor, DEFAULT_DRAIN_INTERVAL_MS);
    }

    SseCoalescingExecutor(
            ThreadPoolTaskExecutor delegate,
            Function<Runnable, Object> keyExtractor,
            long drainIntervalMs
    ) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.keyExtractor = keyExtractor != null ? keyExtractor : SseCoalescingExecutor::defaultKey;
        this.drainIntervalMs = Math.max(5L, drainIntervalMs);
        this.drainer = new Thread(this::drainLoop, "sse-coalesce-drainer");
        this.drainer.setDaemon(true);
        this.drainer.start();
    }

    /**
     * Wraps an already-initialized {@link ThreadPoolTaskExecutor}.
     */
    public static SseCoalescingExecutor wrap(
            ThreadPoolTaskExecutor delegate,
            Function<Runnable, Object> keyExtractor
    ) {
        return new SseCoalescingExecutor(delegate, keyExtractor);
    }

    private static Object defaultKey(Runnable task) {
        return GLOBAL_KEY;
    }

    @Override
    public void execute(Runnable task) {
        if (task == null) {
            return;
        }
        try {
            delegate.execute(task);
        } catch (RejectedExecutionException saturated) {
            rejectedCount.incrementAndGet();
            park(task);
        }
    }

    private void park(Runnable task) {
        Object key = keyExtractor.apply(task);
        if (key == null) {
            key = GLOBAL_KEY;
        }
        Object resolvedKey = key;
        boolean[] replaced = {false};
        pending.compute(resolvedKey, (k, existing) -> {
            if (existing != null) {
                replaced[0] = true;
            }
            return task;
        });
        if (replaced[0]) {
            coalescedCount.incrementAndGet();
        }
        // Delivery for this channel may be incomplete until the parked task is drained. Record the
        // gap so an SSE reconnect is answered with an explicit reset snapshot instead of a silent
        // partial replay.
        deliveryGapEpoch.incrementAndGet();
        if (gapAppliedByChannel.size() > MAX_GAP_CHANNEL_ENTRIES) {
            gapAppliedByChannel.clear();
        }
        synchronized (drainSignal) {
            drainSignal.notifyAll();
        }
    }

    private void drainLoop() {
        while (running) {
            Runnable next = null;
            Object nextKey = null;
            Iterator<Map.Entry<Object, Runnable>> it = pending.entrySet().iterator();
            if (it.hasNext()) {
                Map.Entry<Object, Runnable> entry = it.next();
                nextKey = entry.getKey();
                next = entry.getValue();
            }

            if (next == null) {
                waitForSignal();
                continue;
            }

            try {
                delegate.execute(next);
                pending.remove(nextKey, next);
                synchronized (drainSignal) {
                    drainSignal.notifyAll();
                }
            } catch (RejectedExecutionException stillSaturated) {
                waitForSignal();
            } catch (RuntimeException ex) {
                // Drop the offending task so the drainer never spins forever on it.
                pending.remove(nextKey, next);
                log.warn("[SSE] coalescing drainer dropped task key={} error={}", nextKey, ex.getMessage());
            }
        }
    }

    private void waitForSignal() {
        synchronized (drainSignal) {
            try {
                drainSignal.wait(drainIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                running = false;
            }
        }
    }

    public long getRejectedCount() {
        return rejectedCount.get();
    }

    public long getCoalescedCount() {
        return coalescedCount.get();
    }

    public int getPendingKeyCount() {
        return pending.size();
    }

    /**
     * Current delivery-gap generation. Incremented whenever a fan-out task is parked because the
     * bounded pool rejected it, meaning a committed event may not yet be recorded for replay.
     */
    public long getDeliveryGapEpoch() {
        return deliveryGapEpoch.get();
    }

    /**
     * Returns {@code true} when a delivery gap occurred for {@code channelKey} since the last time this
     * channel was asked. The caller responds with one explicit reset snapshot, then the gap is consumed.
     * The first observation of a channel never reports a gap, so a brand-new channel still cold-starts.
     */
    public boolean hasUnresolvedGap(Object channelKey) {
        Object key = channelKey != null ? channelKey : GLOBAL_KEY;
        long current = deliveryGapEpoch.get();
        Long applied = gapAppliedByChannel.get(key);
        if (applied == null) {
            gapAppliedByChannel.putIfAbsent(key, current);
            return false;
        }
        if (current > applied) {
            gapAppliedByChannel.put(key, current);
            return true;
        }
        return false;
    }

    public ThreadPoolTaskExecutor getDelegate() {
        return delegate;
    }

    /**
     * Stops the drainer and the delegate pool, primarily for tests and shutdown hooks.
     */
    public void shutdown() {
        running = false;
        synchronized (drainSignal) {
            drainSignal.notifyAll();
        }
        delegate.shutdown();
    }
}