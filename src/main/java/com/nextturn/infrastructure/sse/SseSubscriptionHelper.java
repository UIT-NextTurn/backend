package com.nextturn.infrastructure.sse;

import com.nextturn.infrastructure.sse.SseEventReplayBuffer.BufferedEvent;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer.ReplayPlan;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Shared subscription, replay-drain, and deduplicated live delivery helpers for SSE broadcasters.
 * Enforces contract ordering: {@code allocateSnapshot} runs before snapshot state reads, contiguous
 * reconnects never resend a leading snapshot, and concurrent events are strictly deduplicated.
 */
public final class SseSubscriptionHelper {

    public static final long SSE_RECONNECT_TIME_MS = 3000L;

    private SseSubscriptionHelper() {
    }

    /**
     * Resolves an SSE resume cursor giving priority to the standard {@code Last-Event-ID} header
     * over the {@code lastEventId} query parameter fallback.
     */
    public static String resolveCursor(String headerLastEventId, String queryLastEventId) {
        if (headerLastEventId != null && !headerLastEventId.isBlank()) {
            return headerLastEventId.trim();
        }
        if (queryLastEventId != null && !queryLastEventId.isBlank()) {
            return queryLastEventId.trim();
        }
        return null;
    }

    /**
     * Chooses the reset reason for a subscription. A known work-date rollover wins; otherwise a
     * delivery gap recorded by the fan-out executor forces one explicit {@code REPLAY_GAP} snapshot.
     */
    public static SseResetReason resolveResetReason(
            SseCoalescingExecutor deliveryExecutor,
            Object channelKey,
            SseResetReason preferredReason
    ) {
        if (preferredReason != null) {
            return preferredReason;
        }
        if (deliveryExecutor != null && deliveryExecutor.hasUnresolvedGap(channelKey)) {
            return SseResetReason.REPLAY_GAP;
        }
        return null;
    }

    /**
     * Executes a full SSE subscribe cycle (contiguous replay or snapshot + concurrent catch-up drain).
     *
     * @param emitter          newly created emitter for the subscriber
     * @param channelKey       replay channel key
     * @param lastEventId      raw cursor from {@code Last-Event-ID} header or {@code lastEventId} query param
     * @param forceResetReason optional non-null override forcing a snapshot reset (e.g. {@code WORK_DATE_ROLLOVER})
     * @param replayBuffer     channel replay buffer
     * @param lastDeliveredSeq per-emitter monotonic watermark map
     * @param snapshotEventName SSE {@code event:} name when emitting a snapshot frame
     * @param snapshotSupplier produces the snapshot payload using the resolved {@link SseResetReason}
     * @param registerEmitter  callback inserting the emitter into active subscriber collections
     * @param onSendFailure    cleanup callback invoked if writing initial frames fails
     * @param <T>              SSE payload type
     */
    public static <T> void subscribeWithReplay(
            SseEmitter emitter,
            String channelKey,
            String lastEventId,
            SseResetReason forceResetReason,
            SseEventReplayBuffer<T> replayBuffer,
            ConcurrentMap<SseEmitter, AtomicLong> lastDeliveredSeq,
            String snapshotEventName,
            Function<SseResetReason, T> snapshotSupplier,
            Consumer<SseEmitter> registerEmitter,
            Runnable onSendFailure
    ) {
        ReplayPlan<T> plan = forceResetReason == null
                ? replayBuffer.planSubscription(channelKey, lastEventId)
                : new ReplayPlan<>(false, forceResetReason, List.of());

        AtomicLong deliveredTracker = new AtomicLong(0L);

        if (plan.contiguous()) {
            long cursorSeq = Math.max(0L, replayBuffer.parseSequenceIfSameBoot(lastEventId));
            synchronized (emitter) {
                lastDeliveredSeq.put(emitter, deliveredTracker);
                registerEmitter.accept(emitter);

                boolean sentAny = false;
                long maxSentSeq = cursorSeq;

                for (BufferedEvent<T> missed : plan.events()) {
                    if (!deliverBufferedFrame(emitter, missed, snapshotEventName, !sentAny)) {
                        onSendFailure.run();
                        return;
                    }
                    sentAny = true;
                    maxSentSeq = Math.max(maxSentSeq, missed.sequence());
                }

                for (BufferedEvent<T> concurrent : replayBuffer.eventsAfter(channelKey, maxSentSeq)) {
                    if (!deliverBufferedFrame(emitter, concurrent, snapshotEventName, !sentAny)) {
                        onSendFailure.run();
                        return;
                    }
                    sentAny = true;
                    maxSentSeq = Math.max(maxSentSeq, concurrent.sequence());
                }

                if (!sentAny && !sendConnectedComment(emitter)) {
                    onSendFailure.run();
                    return;
                }
                deliveredTracker.set(maxSentSeq);
            }
            return;
        }

        // Allocate snapshot cursor BEFORE snapshot DB read so concurrent post-commit updates get > seq.
        SseResetReason effectiveReason = forceResetReason != null ? forceResetReason : plan.resetReason();
        BufferedEvent<T> snapshotMeta = replayBuffer.allocateSnapshot(channelKey);
        T snapshotPayload = snapshotSupplier.apply(effectiveReason);

        synchronized (emitter) {
            lastDeliveredSeq.put(emitter, deliveredTracker);
            registerEmitter.accept(emitter);

            if (!sendFrame(emitter, snapshotEventName, snapshotMeta.eventId(), snapshotPayload, true)) {
                onSendFailure.run();
                return;
            }

            long maxSentSeq = snapshotMeta.sequence();
            for (BufferedEvent<T> concurrent : replayBuffer.eventsAfter(channelKey, maxSentSeq)) {
                if (!deliverBufferedFrame(emitter, concurrent, snapshotEventName, false)) {
                    onSendFailure.run();
                    return;
                }
                maxSentSeq = Math.max(maxSentSeq, concurrent.sequence());
            }
            deliveredTracker.set(maxSentSeq);
        }
    }

    /**
     * Emits a live recorded event only if its sequence exceeds the emitter's last delivered sequence.
     *
     * @return {@code true} if skipped as already delivered or written successfully; {@code false} if dead emitter
     */
    public static <T> boolean deliverLiveIfNewer(
            SseEmitter emitter,
            ConcurrentMap<SseEmitter, AtomicLong> lastDeliveredSeq,
            String eventName,
            BufferedEvent<T> event
    ) {
        if (event == null) {
            return true;
        }
        synchronized (emitter) {
            AtomicLong tracker = lastDeliveredSeq.get(emitter);
            if (tracker != null && event.sequence() <= tracker.get()) {
                return true;
            }
            String effectiveName = (eventName != null && !eventName.isBlank()) ? eventName : event.eventName();
            if (!sendFrame(emitter, effectiveName, event.eventId(), event.payload(), false)) {
                return false;
            }
            if (tracker != null) {
                tracker.accumulateAndGet(event.sequence(), Math::max);
            }
            return true;
        }
    }

    public static <T> boolean sendFrame(
            SseEmitter emitter,
            String eventName,
            String eventId,
            T payload,
            boolean includeReconnectTime
    ) {
        try {
            SseEmitter.SseEventBuilder builder = SseEmitter.event()
                    .data(payload, MediaType.APPLICATION_JSON);
            if (eventName != null && !eventName.isBlank()) {
                builder.name(eventName);
            }
            if (eventId != null && !eventId.isBlank()) {
                builder.id(eventId);
            }
            if (includeReconnectTime) {
                builder.reconnectTime(SSE_RECONNECT_TIME_MS);
            }
            emitter.send(builder);
            return true;
        } catch (IOException | IllegalStateException ex) {
            safeCompleteEmitter(emitter, ex);
            return false;
        }
    }

    public static boolean sendConnectedComment(SseEmitter emitter) {
        try {
            emitter.send(SseEmitter.event()
                    .reconnectTime(SSE_RECONNECT_TIME_MS)
                    .comment("connected"));
            return true;
        } catch (IOException | IllegalStateException ex) {
            safeCompleteEmitter(emitter, ex);
            return false;
        }
    }

    private static void safeCompleteEmitter(SseEmitter emitter, Exception cause) {
        try {
            if (cause instanceof IOException) {
                emitter.completeWithError(cause);
            } else {
                emitter.complete();
            }
        } catch (Exception ignored) {
            // Emitter is already completed or response stream is closed
        }
    }

    private static <T> boolean deliverBufferedFrame(
            SseEmitter emitter,
            BufferedEvent<T> buffered,
            String fallbackEventName,
            boolean includeReconnectTime
    ) {
        String eventName = (buffered.eventName() != null && !buffered.eventName().isBlank())
                ? buffered.eventName()
                : fallbackEventName;
        return sendFrame(emitter, eventName, buffered.eventId(), buffered.payload(), includeReconnectTime);
    }
}
