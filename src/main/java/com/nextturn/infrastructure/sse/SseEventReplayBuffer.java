package com.nextturn.infrastructure.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToLongFunction;

/**
 * Thread-safe bounded per-channel SSE replay buffer with:
 * <ul>
 *     <li>Unique monotonic frame IDs ({@code <bootId>.<sequence>}) allocated for both snapshots and live events</li>
 *     <li>Explicit detection of {@code COLD_START}, {@code CONTIGUOUS}, {@code REPLAY_GAP}, {@code SERVER_RESTART}, and {@code CHANNEL_EVICTED}</li>
 *     <li>Dual retention bounds: count cap (default 100 events) and TTL window (10m Lobby/Ticket, 5m Dashboard)</li>
 *     <li>Global 256 MiB per-replica memory enforcement via oldest-channel eviction</li>
 * </ul>
 *
 * @param <T> SSE payload type
 */
public class SseEventReplayBuffer<T> implements SseReplayMemoryTracker.EvictableBuffer {

    public static final int DEFAULT_MAX_EVENTS_PER_CHANNEL = 100;
    public static final Duration DEFAULT_RETENTION_WINDOW = Duration.ofMinutes(10);
    private static final long CHANNEL_OVERHEAD_BYTES = 512L;
    private static final long ENTRY_OVERHEAD_BYTES = 256L;
    private static final int MAX_EVICTION_TOMBSTONES = 100_000;

    private static final ObjectMapper DEFAULT_OBJECT_MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final String bootId;
    private final int maxEventsPerChannel;
    private final Duration retentionWindow;
    private final Clock clock;
    private final SseReplayMemoryTracker memoryTracker;
    private final ToLongFunction<T> payloadBytesEstimator;

    private final ConcurrentHashMap<String, ChannelBuffer<T>> channels = new ConcurrentHashMap<>();
    private final Map<String, Boolean> ttlExpiredChannels = lruTombstoneMap();
    private final Map<String, Boolean> memoryEvictedChannels = lruTombstoneMap();

    public SseEventReplayBuffer() {
        this(DEFAULT_MAX_EVENTS_PER_CHANNEL);
    }

    public SseEventReplayBuffer(int maxEventsPerChannel) {
        this(maxEventsPerChannel, DEFAULT_RETENTION_WINDOW, Clock.systemDefaultZone(), new SseReplayMemoryTracker(), defaultEstimator());
    }

    public SseEventReplayBuffer(
            int maxEventsPerChannel,
            Duration retentionWindow,
            Clock clock,
            SseReplayMemoryTracker memoryTracker
    ) {
        this(maxEventsPerChannel, retentionWindow, clock, memoryTracker, defaultEstimator());
    }

    public SseEventReplayBuffer(
            int maxEventsPerChannel,
            Duration retentionWindow,
            Clock clock,
            SseReplayMemoryTracker memoryTracker,
            ToLongFunction<T> payloadBytesEstimator
    ) {
        this.bootId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        this.maxEventsPerChannel = Math.max(1, maxEventsPerChannel);
        this.retentionWindow = retentionWindow != null ? retentionWindow : DEFAULT_RETENTION_WINDOW;
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
        this.memoryTracker = memoryTracker != null ? memoryTracker : new SseReplayMemoryTracker();
        this.payloadBytesEstimator = payloadBytesEstimator != null ? payloadBytesEstimator : defaultEstimator();
        this.memoryTracker.register(this);
    }

    public record BufferedEvent<T>(
            long sequence,
            String eventId,
            String eventName,
            T payload,
            Instant recordedAt,
            long estimatedBytes
    ) {
    }

    public record ReplayPlan<T>(
            boolean contiguous,
            SseResetReason resetReason,
            List<BufferedEvent<T>> events
    ) {
    }

    private record CursorStamp(long sequence, Instant recordedAt) {
    }

    public String getBootId() {
        return bootId;
    }

    public boolean hasChannel(String channelKey) {
        sweepExpiredChannels();
        return channels.containsKey(normalizeKey(channelKey));
    }

    public int activeChannelCount() {
        return channels.size();
    }

    /**
     * Allocates a fresh unique monotonic ID ({@code <bootId>.<sequence>}) for a snapshot frame.
     */
    public BufferedEvent<T> allocateSnapshot(String channelKey) {
        Instant now = Instant.now(clock);
        sweepExpiredChannels(now);
        String key = normalizeKey(channelKey);
        clearTombstones(key);

        boolean[] created = {false};
        ChannelBuffer<T> buffer = channels.computeIfAbsent(key, k -> {
            created[0] = true;
            return new ChannelBuffer<>(now);
        });
        if (created[0]) {
            memoryTracker.adjustBytes(CHANNEL_OVERHEAD_BYTES);
        }

        BufferedEvent<T> allocated = buffer.allocateSnapshot(bootId, now);
        if (created[0]) {
            memoryTracker.ensureWithinBudget();
        }
        return allocated;
    }

    /**
     * Records a live event for the given channel, allocating its unique sequence and enforcing
     * count, TTL, and global memory bounds.
     */
    public BufferedEvent<T> record(String channelKey, String eventName, T payload) {
        Instant now = Instant.now(clock);
        sweepExpiredChannels(now);
        String key = normalizeKey(channelKey);
        clearTombstones(key);

        long payloadBytes = payload != null ? Math.max(0L, payloadBytesEstimator.applyAsLong(payload)) : 0L;
        long entryBytes = ENTRY_OVERHEAD_BYTES + payloadBytes;

        boolean[] created = {false};
        ChannelBuffer<T> buffer = channels.computeIfAbsent(key, k -> {
            created[0] = true;
            return new ChannelBuffer<>(now);
        });

        ChannelBuffer.AppendResult<T> result = buffer.append(
                bootId,
                eventName,
                payload,
                now,
                entryBytes,
                maxEventsPerChannel,
                retentionWindow
        );
        long netDelta = (created[0] ? CHANNEL_OVERHEAD_BYTES : 0L) + result.netBytesDelta();
        memoryTracker.adjustBytes(netDelta);
        memoryTracker.ensureWithinBudget();
        return result.event();
    }

    /**
     * Backward-compatible convenience overload recording an unnamed live event.
     */
    public BufferedEvent<T> record(String channelKey, T payload) {
        return record(channelKey, null, payload);
    }

    /**
     * Evaluates whether a subscriber cursor represents a cold start, contiguous replay,
     * or explicit reset ({@code REPLAY_GAP}, {@code SERVER_RESTART}, {@code CHANNEL_EVICTED}).
     */
    public ReplayPlan<T> planSubscription(String channelKey, String rawCursor) {
        Instant now = Instant.now(clock);
        sweepExpiredChannels(now);

        if (rawCursor == null || rawCursor.isBlank()) {
            return new ReplayPlan<>(false, SseResetReason.COLD_START, List.of());
        }

        ParsedCursor parsed = parseCursor(rawCursor);
        if (parsed == null) {
            return new ReplayPlan<>(false, SseResetReason.REPLAY_GAP, List.of());
        }
        if (!bootId.equals(parsed.bootId())) {
            return new ReplayPlan<>(false, SseResetReason.SERVER_RESTART, List.of());
        }

        String key = normalizeKey(channelKey);
        ChannelBuffer<T> buffer = channels.get(key);
        if (buffer == null) {
            if (isMemoryEvicted(key)) {
                return new ReplayPlan<>(false, SseResetReason.CHANNEL_EVICTED, List.of());
            }
            if (isTtlExpired(key)) {
                return new ReplayPlan<>(false, SseResetReason.REPLAY_GAP, List.of());
            }
            return new ReplayPlan<>(false, SseResetReason.CHANNEL_EVICTED, List.of());
        }

        ChannelBuffer.PlanWithBytes<T> plan = buffer.planReplay(parsed.sequence(), now, retentionWindow);
        if (plan.deltaBytesFreed() != 0L) {
            memoryTracker.adjustBytes(-plan.deltaBytesFreed());
        }
        return plan.plan();
    }

    /**
     * Returns all retained events strictly newer than {@code afterSequence}.
     */
    public List<BufferedEvent<T>> eventsAfter(String channelKey, long afterSequence) {
        if (afterSequence < 0L) {
            return List.of();
        }
        Instant now = Instant.now(clock);
        ChannelBuffer<T> buffer = channels.get(normalizeKey(channelKey));
        if (buffer == null) {
            return List.of();
        }
        ChannelBuffer.EventsResult<T> res = buffer.eventsAfter(afterSequence, now, retentionWindow);
        if (res.bytesFreed() != 0L) {
            memoryTracker.adjustBytes(-res.bytesFreed());
        }
        return res.events();
    }

    public long currentSequence(String channelKey) {
        ChannelBuffer<T> buffer = channels.get(normalizeKey(channelKey));
        return buffer != null ? buffer.currentSequence() : 0L;
    }

    /**
     * Parses a cursor sequence if it belongs to this server boot ID. Supports both the contract
     * format ({@code <bootId>.<seq>}) and legacy format ({@code <bootId>-<seq>}).
     */
    public long parseSequenceIfSameBoot(String lastEventId) {
        ParsedCursor parsed = parseCursor(lastEventId);
        return (parsed != null && bootId.equals(parsed.bootId())) ? parsed.sequence() : -1L;
    }

    public boolean isSameBootCursor(String lastEventId) {
        ParsedCursor parsed = parseCursor(lastEventId);
        return parsed != null && bootId.equals(parsed.bootId());
    }

    /**
     * Returns {@code true} when {@code rawCursor} belongs to this boot ID and falls within an active
     * (non-expired) channel's issued sequence range, without refreshing that channel's activity timestamp.
     */
    public boolean hasChannelSequence(String channelKey, String rawCursor) {
        ParsedCursor parsed = parseCursor(rawCursor);
        if (parsed == null || !bootId.equals(parsed.bootId()) || parsed.sequence() <= 0L) {
            return false;
        }
        sweepExpiredChannels(Instant.now(clock));
        ChannelBuffer<T> buffer = channels.get(normalizeKey(channelKey));
        return buffer != null && parsed.sequence() <= buffer.currentSequence();
    }

    /**
     * Removes any idle channels whose last activity exceeded {@link #retentionWindow}.
     */
    public int sweepExpiredChannels() {
        return sweepExpiredChannels(Instant.now(clock));
    }

    private int sweepExpiredChannels(Instant now) {
        Instant cutoff = now.minus(retentionWindow);
        int removedCount = 0;
        for (Map.Entry<String, ChannelBuffer<T>> entry : channels.entrySet()) {
            String key = entry.getKey();
            ChannelBuffer<T> buffer = entry.getValue();
            if (buffer.isExpired(cutoff)) {
                long freed = removeChannel(key, buffer, false);
                if (freed > 0L) {
                    removedCount++;
                }
            }
        }
        return removedCount;
    }

    @Override
    public Instant oldestChannelActivity() {
        Instant oldest = null;
        for (ChannelBuffer<T> buffer : channels.values()) {
            Instant candidate = buffer.lastActivityAt();
            if (candidate != null && (oldest == null || candidate.isBefore(oldest))) {
                oldest = candidate;
            }
        }
        return oldest;
    }

    @Override
    public boolean evictOldestChannel() {
        String oldestKey = null;
        ChannelBuffer<T> oldestBuffer = null;
        Instant oldestTime = null;
        for (Map.Entry<String, ChannelBuffer<T>> entry : channels.entrySet()) {
            Instant candidate = entry.getValue().lastActivityAt();
            if (candidate != null && (oldestTime == null || candidate.isBefore(oldestTime))) {
                oldestTime = candidate;
                oldestKey = entry.getKey();
                oldestBuffer = entry.getValue();
            }
        }
        if (oldestKey == null) {
            return false;
        }
        return removeChannel(oldestKey, oldestBuffer, true) > 0L;
    }

    private long removeChannel(String key, ChannelBuffer<T> expectedBuffer, boolean memoryEviction) {
        long[] freed = {0L};
        channels.computeIfPresent(key, (k, existing) -> {
            if (existing != expectedBuffer) {
                return existing;
            }
            freed[0] = existing.totalChannelBytes();
            return null;
        });
        if (freed[0] > 0L) {
            memoryTracker.adjustBytes(-freed[0]);
            if (memoryEviction) {
                synchronized (ttlExpiredChannels) {
                    ttlExpiredChannels.remove(key);
                }
                synchronized (memoryEvictedChannels) {
                    memoryEvictedChannels.put(key, Boolean.TRUE);
                }
            } else {
                synchronized (memoryEvictedChannels) {
                    memoryEvictedChannels.remove(key);
                }
                synchronized (ttlExpiredChannels) {
                    ttlExpiredChannels.put(key, Boolean.TRUE);
                }
            }
        }
        return freed[0];
    }

    private void clearTombstones(String key) {
        synchronized (ttlExpiredChannels) {
            ttlExpiredChannels.remove(key);
        }
        synchronized (memoryEvictedChannels) {
            memoryEvictedChannels.remove(key);
        }
    }

    private boolean isTtlExpired(String key) {
        synchronized (ttlExpiredChannels) {
            return ttlExpiredChannels.containsKey(key);
        }
    }

    private boolean isMemoryEvicted(String key) {
        synchronized (memoryEvictedChannels) {
            return memoryEvictedChannels.containsKey(key);
        }
    }

    private record ParsedCursor(String bootId, long sequence) {
    }

    private static ParsedCursor parseCursor(String rawCursor) {
        if (rawCursor == null || rawCursor.isBlank()) {
            return null;
        }
        String trimmed = rawCursor.trim();
        int sep = trimmed.lastIndexOf('.');
        if (sep <= 0) {
            sep = trimmed.lastIndexOf('-');
        }
        if (sep <= 0 || sep >= trimmed.length() - 1) {
            return null;
        }
        String parsedBootId = trimmed.substring(0, sep);
        try {
            long seq = Long.parseLong(trimmed.substring(sep + 1));
            return seq >= 0L ? new ParsedCursor(parsedBootId, seq) : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String normalizeKey(String key) {
        return (key != null && !key.isBlank()) ? key.trim().toLowerCase() : "default";
    }

    private static <T> ToLongFunction<T> defaultEstimator() {
        return payload -> {
            if (payload == null) {
                return 0L;
            }
            try {
                return DEFAULT_OBJECT_MAPPER.writeValueAsBytes(payload).length;
            } catch (Exception ex) {
                return 512L;
            }
        };
    }

    private static Map<String, Boolean> lruTombstoneMap() {
        return Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > MAX_EVICTION_TOMBSTONES;
            }
        });
    }

    private static final class ChannelBuffer<T> {
        private final AtomicLong sequence = new AtomicLong(0L);
        private final Deque<BufferedEvent<T>> ring = new ArrayDeque<>();
        private final Deque<CursorStamp> validCursors = new ArrayDeque<>();
        private volatile Instant lastActivityAt;
        private long oldestLostLiveSeq = 0L;
        private long retainedPayloadBytes = 0L;

        private record AppendResult<T>(BufferedEvent<T> event, long netBytesDelta) {
        }

        private record PlanWithBytes<T>(ReplayPlan<T> plan, long deltaBytesFreed) {
        }

        private record EventsResult<T>(List<BufferedEvent<T>> events, long bytesFreed) {
        }

        ChannelBuffer(Instant createdAt) {
            this.lastActivityAt = createdAt;
        }

        synchronized BufferedEvent<T> allocateSnapshot(String bootId, Instant now) {
            long seq = sequence.incrementAndGet();
            String id = bootId + "." + seq;
            validCursors.addLast(new CursorStamp(seq, now));
            lastActivityAt = now;
            return new BufferedEvent<>(seq, id, null, null, now, 0L);
        }

        synchronized AppendResult<T> append(
                String bootId,
                String eventName,
                T payload,
                Instant now,
                long entryBytes,
                int maxCapacity,
                Duration retentionWindow
        ) {
            long freedBytes = pruneExpiredLocked(now, retentionWindow);

            long seq = sequence.incrementAndGet();
            String id = bootId + "." + seq;
            BufferedEvent<T> event = new BufferedEvent<>(seq, id, eventName, payload, now, entryBytes);
            ring.addLast(event);
            validCursors.addLast(new CursorStamp(seq, now));
            retainedPayloadBytes += entryBytes;
            lastActivityAt = now;

            while (ring.size() > maxCapacity) {
                BufferedEvent<T> evicted = ring.removeFirst();
                oldestLostLiveSeq = Math.max(oldestLostLiveSeq, evicted.sequence());
                retainedPayloadBytes -= evicted.estimatedBytes();
                freedBytes += evicted.estimatedBytes();
            }
            pruneObsoleteCursorsLocked();
            return new AppendResult<>(event, entryBytes - freedBytes);
        }

        synchronized PlanWithBytes<T> planReplay(long clientSeq, Instant now, Duration retentionWindow) {
            long freedBytes = pruneExpiredLocked(now, retentionWindow);
            long currentSeq = sequence.get();
            if (clientSeq > currentSeq || clientSeq < oldestLostLiveSeq || !hasValidCursorLocked(clientSeq)) {
                return new PlanWithBytes<>(new ReplayPlan<>(false, SseResetReason.REPLAY_GAP, List.of()), freedBytes);
            }

            List<BufferedEvent<T>> missed = new ArrayList<>();
            for (BufferedEvent<T> item : ring) {
                if (item.sequence() > clientSeq) {
                    missed.add(item);
                }
            }
            lastActivityAt = now;
            return new PlanWithBytes<>(new ReplayPlan<>(true, null, missed), freedBytes);
        }

        synchronized EventsResult<T> eventsAfter(long afterSequence, Instant now, Duration retentionWindow) {
            long freedBytes = pruneExpiredLocked(now, retentionWindow);
            if (ring.isEmpty() || sequence.get() <= afterSequence) {
                return new EventsResult<>(List.of(), freedBytes);
            }
            List<BufferedEvent<T>> missed = new ArrayList<>();
            for (BufferedEvent<T> item : ring) {
                if (item.sequence() > afterSequence) {
                    missed.add(item);
                }
            }
            return new EventsResult<>(missed, freedBytes);
        }

        synchronized long totalChannelBytes() {
            return CHANNEL_OVERHEAD_BYTES + retainedPayloadBytes;
        }

        long currentSequence() {
            return sequence.get();
        }

        Instant lastActivityAt() {
            return lastActivityAt;
        }

        boolean isExpired(Instant cutoff) {
            return lastActivityAt.isBefore(cutoff);
        }

        private long pruneExpiredLocked(Instant now, Duration retentionWindow) {
            Instant cutoff = now.minus(retentionWindow);
            long freed = 0L;
            while (!ring.isEmpty() && ring.peekFirst().recordedAt().isBefore(cutoff)) {
                BufferedEvent<T> expired = ring.removeFirst();
                oldestLostLiveSeq = Math.max(oldestLostLiveSeq, expired.sequence());
                retainedPayloadBytes -= expired.estimatedBytes();
                freed += expired.estimatedBytes();
            }
            while (!validCursors.isEmpty() && validCursors.peekFirst().recordedAt().isBefore(cutoff)) {
                validCursors.removeFirst();
            }
            pruneObsoleteCursorsLocked();
            return freed;
        }

        private void pruneObsoleteCursorsLocked() {
            while (!validCursors.isEmpty() && validCursors.peekFirst().sequence() < oldestLostLiveSeq) {
                validCursors.removeFirst();
            }
        }

        private boolean hasValidCursorLocked(long targetSeq) {
            for (CursorStamp stamp : validCursors) {
                if (stamp.sequence() == targetSeq) {
                    return true;
                }
            }
            return false;
        }
    }
}
