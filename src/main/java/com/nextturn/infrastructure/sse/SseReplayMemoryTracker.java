package com.nextturn.infrastructure.sse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Enforces the global per-replica SSE replay memory ceiling (default 256 MiB)
 * across all replay buffers, evicting the oldest channels first when exceeded.
 */
@Component
public class SseReplayMemoryTracker {

    public static final long DEFAULT_MAX_TOTAL_BYTES = 256L * 1024L * 1024L;

    interface EvictableBuffer {
        Instant oldestChannelActivity();
        boolean evictOldestChannel();
    }

    private final long maxTotalBytes;
    private final AtomicLong totalBytes = new AtomicLong(0L);
    private final List<EvictableBuffer> buffers = new CopyOnWriteArrayList<>();
    private final Object evictionLock = new Object();

    @Autowired
    public SseReplayMemoryTracker(
            @Value("${nextturn.sse.replay.max-total-bytes:268435456}") long maxTotalBytes
    ) {
        this.maxTotalBytes = Math.max(1024L, maxTotalBytes);
    }

    public SseReplayMemoryTracker() {
        this(DEFAULT_MAX_TOTAL_BYTES);
    }

    void register(EvictableBuffer buffer) {
        if (buffer != null && !buffers.contains(buffer)) {
            buffers.add(buffer);
        }
    }

    void unregister(EvictableBuffer buffer) {
        if (buffer != null) {
            buffers.remove(buffer);
        }
    }

    void adjustBytes(long delta) {
        if (delta == 0L) {
            return;
        }
        long updated = totalBytes.addAndGet(delta);
        if (updated < 0L) {
            totalBytes.compareAndSet(updated, 0L);
        }
    }

    /**
     * Evicts the globally oldest channels across all registered replay buffers until
     * total estimated memory falls within {@link #maxTotalBytes}.
     */
    void ensureWithinBudget() {
        if (totalBytes.get() <= maxTotalBytes) {
            return;
        }
        synchronized (evictionLock) {
            while (totalBytes.get() > maxTotalBytes) {
                EvictableBuffer oldestBuffer = null;
                Instant oldestTime = null;
                for (EvictableBuffer buffer : buffers) {
                    Instant candidate = buffer.oldestChannelActivity();
                    if (candidate != null && (oldestTime == null || candidate.isBefore(oldestTime))) {
                        oldestTime = candidate;
                        oldestBuffer = buffer;
                    }
                }
                if (oldestBuffer == null || !oldestBuffer.evictOldestChannel()) {
                    break;
                }
            }
        }
    }

    public long getTotalEstimatedBytes() {
        return Math.max(0L, totalBytes.get());
    }

    public long getMaxTotalBytes() {
        return maxTotalBytes;
    }
}
