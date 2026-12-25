package com.nextturn.service.ticket.impl;

import com.nextturn.dto.ticket.TicketQueueEventResponse;
import com.nextturn.dto.ticket.TicketResponse;
import com.nextturn.enums.TicketStatus;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer.BufferedEvent;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer.ReplayPlan;
import com.nextturn.infrastructure.sse.SseCoalescingExecutor;
import com.nextturn.infrastructure.sse.SseHeartbeatExecutor;
import com.nextturn.infrastructure.sse.SseReplayMemoryTracker;
import com.nextturn.infrastructure.sse.SseResponseHeadersInterceptor;
import com.nextturn.infrastructure.sse.SseSubscriptionHelper;
import com.nextturn.infrastructure.sse.TenantSseConnectionLimiter;
import com.nextturn.service.ticket.TenantTicketQueryService;
import com.nextturn.service.ticket.TenantTicketSseBroadcaster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe SSE connection registry backed by {@link ConcurrentHashMap} for pushing
 * real-time queue progress updates to virtual ticket screens without polling (REQ-TICKET-03).
 */
@Component
public class TenantTicketSseBroadcasterImpl implements TenantTicketSseBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(TenantTicketSseBroadcasterImpl.class);
    /**
     * Long-lived emitter (no artificial 30-minute cutoff); dead peers are evicted by periodic heartbeats.
     */
    private static final long SSE_TIMEOUT_MS = 0L;
    private static final Duration DEFAULT_TICKET_RETENTION = Duration.ofMinutes(10);

    /**
     * Maps {@code queueKey (tenantCode:serviceId:workDate)} -> ({@code ticketId} -> lock-free set of active {@link SseEmitter}s).
     * Supports multiple concurrent devices/tabs watching the same ticket with O(1) add/remove.
     */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Set<SseEmitter>>> queueSubscribers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Instant>> observedTickets =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SseEmitter, AtomicLong> lastDeliveredSeq = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SseEmitter, Runnable> slotCleanups = new ConcurrentHashMap<>();
    private final Set<SseEmitter> authorizedEmitters = ConcurrentHashMap.newKeySet();
    private final AtomicLong globalBroadcastCounter = new AtomicLong(0L);

    private final TenantTicketQueryService ticketQueryService;
    private TenantSseConnectionLimiter connectionLimiter;
    private Clock clock = Clock.systemDefaultZone();
    private int replayBufferSize = SseEventReplayBuffer.DEFAULT_MAX_EVENTS_PER_CHANNEL;
    private Duration replayRetention = DEFAULT_TICKET_RETENTION;
    private SseReplayMemoryTracker replayMemoryTracker = new SseReplayMemoryTracker();
    private SseEventReplayBuffer<TicketQueueEventResponse> replayBuffer;
    private SseHeartbeatExecutor heartbeatExecutor;
    private SseCoalescingExecutor deliveryExecutor;

    @Autowired
    public TenantTicketSseBroadcasterImpl(@Autowired(required = false) TenantTicketQueryService ticketQueryService) {
        this(ticketQueryService, Clock.systemDefaultZone(), new SseReplayMemoryTracker());
    }

    public TenantTicketSseBroadcasterImpl(
            TenantTicketQueryService ticketQueryService,
            Clock clock,
            SseReplayMemoryTracker replayMemoryTracker
    ) {
        this.ticketQueryService = ticketQueryService;
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
        this.replayMemoryTracker = replayMemoryTracker != null ? replayMemoryTracker : new SseReplayMemoryTracker();
        rebuildReplayBuffer();
    }

    @Autowired(required = false)
    public void setConnectionLimiter(TenantSseConnectionLimiter connectionLimiter) {
        this.connectionLimiter = connectionLimiter;
    }

    @Autowired(required = false)
    public void setReplayBufferSize(@Value("${nextturn.sse.replay.buffer-size:100}") int replayBufferSize) {
        this.replayBufferSize = replayBufferSize;
        rebuildReplayBuffer();
    }

    @Autowired(required = false)
    public void setReplayRetentionMinutes(@Value("${nextturn.sse.replay.ticket-ttl-minutes:10}") long ttlMinutes) {
        this.replayRetention = Duration.ofMinutes(Math.max(1L, ttlMinutes));
        rebuildReplayBuffer();
    }

    @Autowired(required = false)
    public void setReplayMemoryTracker(SseReplayMemoryTracker replayMemoryTracker) {
        if (replayMemoryTracker != null) {
            this.replayMemoryTracker = replayMemoryTracker;
            rebuildReplayBuffer();
        }
    }

    @Autowired(required = false)
    public void setClock(Clock clock) {
        if (clock != null) {
            this.clock = clock;
            rebuildReplayBuffer();
        }
    }

    @Autowired(required = false)
    public void setHeartbeatExecutor(SseHeartbeatExecutor heartbeatExecutor) {
        this.heartbeatExecutor = heartbeatExecutor;
    }

    /**
     * Optional fan-out executor used to detect delivery gaps and force one reset snapshot instead of
     * replaying an incomplete tail.
     */
    @Autowired(required = false)
    public void setDeliveryExecutor(SseCoalescingExecutor deliveryExecutor) {
        this.deliveryExecutor = deliveryExecutor;
    }

    private void rebuildReplayBuffer() {
        this.replayBuffer = new SseEventReplayBuffer<>(replayBufferSize, replayRetention, clock, replayMemoryTracker);
    }

    @Override
    public SseEmitter subscribe(String tenantCode, String ticketId) {
        return subscribe(tenantCode, ticketId, null, false);
    }

    @Override
    public SseEmitter subscribe(String tenantCode, String ticketId, String lastEventId) {
        return subscribe(tenantCode, ticketId, lastEventId, false);
    }

    @Override
    public SseEmitter subscribe(String tenantCode, String ticketId, String lastEventId, boolean authorized) {
        if (ticketQueryService == null) {
            SseEmitter emitter = createEmitter();
            emitter.complete();
            return emitter;
        }

        String tenantKey = normalizeTenant(tenantCode);
        if (connectionLimiter != null) {
            connectionLimiter.acquireTenantSlot(tenantKey);
        }

        long broadcastEpochBeforeRead = globalBroadcastCounter.get();
        TicketResponse firstSnapshot;
        try {
            firstSnapshot = ticketQueryService.getTicketDetails(ticketId);
        } catch (RuntimeException ex) {
            if (connectionLimiter != null) {
                connectionLimiter.releaseTenantSlot(tenantKey);
            }
            throw ex;
        }

        String resolvedTicketId = firstSnapshot.getId();
        String queueKey = buildQueueKey(tenantKey, firstSnapshot.getServiceId(), firstSnapshot.getWorkDate());
        String ticketChannelKey = buildTicketChannelKey(queueKey, resolvedTicketId);

        if (isTerminalStatus(firstSnapshot.getStatus())) {
            ReplayPlan<TicketQueueEventResponse> terminalPlan = (lastEventId != null && !lastEventId.isBlank())
                    ? replayBuffer.planSubscription(ticketChannelKey, lastEventId)
                    : null;
            if (terminalPlan == null || !terminalPlan.contiguous() || terminalPlan.events().isEmpty()) {
                if (connectionLimiter != null) {
                    connectionLimiter.releaseTenantSlot(tenantKey);
                }
                return null;
            }
            SseEmitter terminalEmitter = createEmitter();
            if (connectionLimiter != null) {
                slotCleanups.put(terminalEmitter, () -> connectionLimiter.releaseTenantSlot(tenantKey));
            }
            Runnable terminalCleanup = () -> releaseTicketSlotOnly(terminalEmitter);
            terminalEmitter.onCompletion(terminalCleanup);
            terminalEmitter.onTimeout(terminalCleanup);
            terminalEmitter.onError(ex -> terminalCleanup.run());

            boolean first = true;
            for (BufferedEvent<TicketQueueEventResponse> missed : terminalPlan.events()) {
                String eventName = missed.eventName() != null ? missed.eventName() : missed.payload().getEventType();
                TicketQueueEventResponse framePayload = withFeedbackIfAuthorized(missed.payload(), firstSnapshot, authorized);
                if (!SseSubscriptionHelper.sendFrame(terminalEmitter, eventName, missed.eventId(), framePayload, first)) {
                    terminalCleanup.run();
                    return terminalEmitter;
                }
                first = false;
            }
            terminalEmitter.complete();
            terminalCleanup.run();
            return terminalEmitter;
        }

        markTicketObserved(queueKey, resolvedTicketId);
        SseEmitter emitter = createEmitter();
        if (authorized) {
            authorizedEmitters.add(emitter);
        }
        if (connectionLimiter != null) {
            slotCleanups.put(emitter, () -> connectionLimiter.releaseTenantSlot(tenantKey));
        }

        Runnable cleanup = () -> removeTicketEmitter(tenantKey, queueKey, resolvedTicketId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            SseSubscriptionHelper.subscribeWithReplay(
                    emitter,
                    ticketChannelKey,
                    lastEventId,
                    SseSubscriptionHelper.resolveResetReason(deliveryExecutor, ticketChannelKey, null),
                    replayBuffer,
                    lastDeliveredSeq,
                    "INITIAL_SNAPSHOT",
                    reason -> {
                        TicketResponse latestSnapshot = firstSnapshot;
                        if (globalBroadcastCounter.get() != broadcastEpochBeforeRead) {
                            try {
                                latestSnapshot = ticketQueryService.getTicketDetails(resolvedTicketId);
                            } catch (Exception ignored) {
                                // Fall back to already fetched snapshot
                            }
                        }
                        return withFeedbackIfAuthorized(
                                toEvent("INITIAL_SNAPSHOT", reason != null ? reason.name() : null, latestSnapshot),
                                latestSnapshot,
                                authorized
                        );
                    },
                    registered -> queueSubscribers.compute(queueKey, (k, existingChannel) -> {
                        ConcurrentHashMap<String, Set<SseEmitter>> channel =
                                existingChannel != null ? existingChannel : new ConcurrentHashMap<>();
                        channel.compute(resolvedTicketId, (tk, existingSet) -> {
                            Set<SseEmitter> set = existingSet != null ? existingSet : ConcurrentHashMap.newKeySet();
                            set.add(registered);
                            return set;
                        });
                        return channel;
                    }),
                    cleanup
            );
        } catch (RuntimeException ex) {
            cleanup.run();
            throw ex;
        }
        return emitter;
    }

    private void releaseTicketSlotOnly(SseEmitter emitter) {
        authorizedEmitters.remove(emitter);
        Runnable slotRelease = slotCleanups.remove(emitter);
        if (slotRelease != null) {
            slotRelease.run();
        }
    }

    private void removeTicketEmitter(String tenantKey, String queueKey, String ticketId, SseEmitter emitter) {
        authorizedEmitters.remove(emitter);
        queueSubscribers.computeIfPresent(queueKey, (k, channel) -> {
            channel.computeIfPresent(ticketId, (tk, set) -> {
                set.remove(emitter);
                return set.isEmpty() ? null : set;
            });
            return channel.isEmpty() ? null : channel;
        });
        lastDeliveredSeq.remove(emitter);

        if (!hasActiveSubscribers(queueKey, ticketId)) {
            refreshTicketObservationIfPresent(queueKey, ticketId);
        }
        releaseTicketSlotOnly(emitter);
    }

    @Override
    public void broadcastQueueUpdate(String tenantCode, String serviceId, LocalDate workDate, String eventType) {
        if (ticketQueryService == null || serviceId == null || workDate == null) {
            return;
        }
        globalBroadcastCounter.incrementAndGet();
        String tenantKey = normalizeTenant(tenantCode);
        String queueKey = buildQueueKey(tenantKey, serviceId, workDate);

        Set<String> targetTicketIds = collectTargetTicketIds(queueKey);
        if (targetTicketIds.isEmpty()) {
            return;
        }

        String previousTenant = TenantContextHolder.getTenantCode();
        try {
            if (tenantCode != null && !tenantCode.isBlank()) {
                TenantContextHolder.setTenantCode(tenantCode);
            }

            // Bounded O(1) batch query for all active/observed tickets in this service queue
            Map<String, TicketResponse> snapshots = ticketQueryService.getTicketDetailsBatch(
                    serviceId, workDate, targetTicketIds
            );
            if (snapshots == null || snapshots.isEmpty()) {
                return;
            }

            ConcurrentHashMap<String, Set<SseEmitter>> channel = queueSubscribers.get(queueKey);
            for (String ticketId : targetTicketIds) {
                TicketResponse updated = snapshots.get(ticketId);
                if (updated == null) {
                    continue;
                }
                TicketQueueEventResponse payload = toEvent(eventType, null, updated);
                BufferedEvent<TicketQueueEventResponse> recorded =
                        replayBuffer.record(buildTicketChannelKey(queueKey, ticketId), eventType, payload);

                Set<SseEmitter> emitters = channel != null ? channel.get(ticketId) : null;
                if (emitters != null && !emitters.isEmpty()) {
                    for (SseEmitter emitter : emitters) {
                        BufferedEvent<TicketQueueEventResponse> toDeliver = recorded;
                        if (authorizedEmitters.contains(emitter)
                                && updated.getStatus() == TicketStatus.COMPLETED
                                && updated.getFeedbackToken() != null
                                && !updated.getFeedbackToken().isBlank()) {
                            TicketQueueEventResponse authorizedPayload =
                                    withFeedbackIfAuthorized(payload, updated, true);
                            toDeliver = new BufferedEvent<>(
                                    recorded.sequence(),
                                    recorded.eventId(),
                                    recorded.eventName(),
                                    authorizedPayload,
                                    recorded.recordedAt(),
                                    recorded.estimatedBytes()
                            );
                        }
                        if (!sendLiveEventIfNewer(emitter, toDeliver)) {
                            removeTicketEmitter(tenantKey, queueKey, ticketId, emitter);
                        }
                    }
                }

                if (isTerminalStatus(updated.getStatus())) {
                    unobserveTicket(queueKey, ticketId);
                    completeAndClearTicketEmitters(tenantKey, queueKey, ticketId);
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.TICKET, "ticket_sse_broadcast")
                    .outcome(LogOutcome.DEGRADED)
                    .tenant(tenantCode)
                    .field("serviceId", serviceId)
                    .cause(ex)
                    .emit();
        } finally {
            if (previousTenant != null) {
                TenantContextHolder.setTenantCode(previousTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    private void completeAndClearTicketEmitters(String tenantKey, String queueKey, String ticketId) {
        ConcurrentHashMap<String, Set<SseEmitter>> channel = queueSubscribers.get(queueKey);
        if (channel == null) {
            return;
        }
        Set<SseEmitter> emitters = channel.get(ticketId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : Set.copyOf(emitters)) {
            safeCompleteEmitter(emitter, null);
            removeTicketEmitter(tenantKey, queueKey, ticketId, emitter);
        }
    }

    private boolean sendLiveEventIfNewer(SseEmitter emitter, BufferedEvent<TicketQueueEventResponse> event) {
        String eventName = event.eventName() != null ? event.eventName()
                : (event.payload() != null ? event.payload().getEventType() : "queue-progress");
        return SseSubscriptionHelper.deliverLiveIfNewer(emitter, lastDeliveredSeq, eventName, event);
    }

    @Override
    public int sendHeartbeats() {
        replayBuffer.sweepExpiredChannels();
        sweepExpiredTicketObservations();

        List<Runnable> heartbeatTasks = new ArrayList<>();
        AtomicInteger sent = new AtomicInteger(0);
        for (Map.Entry<String, ConcurrentHashMap<String, Set<SseEmitter>>> queueEntry : queueSubscribers.entrySet()) {
            String queueKey = queueEntry.getKey();
            String tenantKey = extractTenantFromQueueKey(queueKey);
            ConcurrentHashMap<String, Set<SseEmitter>> channel = queueEntry.getValue();
            if (channel == null || channel.isEmpty()) {
                continue;
            }
            for (Map.Entry<String, Set<SseEmitter>> ticketEntry : channel.entrySet()) {
                String ticketId = ticketEntry.getKey();
                Set<SseEmitter> emitters = ticketEntry.getValue();
                if (emitters == null || emitters.isEmpty()) {
                    continue;
                }
                for (SseEmitter emitter : emitters) {
                    heartbeatTasks.add(() -> {
                        if (sendHeartbeat(emitter, ticketId)) {
                            sent.incrementAndGet();
                        } else {
                            removeTicketEmitter(tenantKey, queueKey, ticketId, emitter);
                        }
                    });
                }
            }
        }

        if (heartbeatExecutor != null && !heartbeatTasks.isEmpty()) {
            heartbeatExecutor.sendAll(heartbeatTasks);
        } else {
            heartbeatTasks.forEach(Runnable::run);
        }
        return sent.get();
    }

    private boolean sendHeartbeat(SseEmitter emitter, String ticketId) {
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            }
            return true;
        } catch (Exception ex) {
            LogContract.debug(log, LogDomain.TICKET, "ticket_sse_heartbeat_evict")
                    .outcome(LogOutcome.DEGRADED)
                    .entity("ticket", maskSensitiveId(ticketId))
                    .cause(ex)
                    .emit();
            safeCompleteEmitter(emitter, ex);
            return false;
        }
    }

    private Set<String> collectTargetTicketIds(String queueKey) {
        Set<String> ids = new HashSet<>();
        ConcurrentHashMap<String, Set<SseEmitter>> channel = queueSubscribers.get(queueKey);
        if (channel != null) {
            for (Map.Entry<String, Set<SseEmitter>> entry : channel.entrySet()) {
                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                    ids.add(entry.getKey());
                }
            }
        }
        ConcurrentHashMap<String, Instant> observed = observedTickets.get(queueKey);
        if (observed != null) {
            Instant now = Instant.now(clock);
            for (Map.Entry<String, Instant> entry : observed.entrySet()) {
                if (!now.isAfter(entry.getValue())) {
                    ids.add(entry.getKey());
                } else {
                    observed.remove(entry.getKey(), entry.getValue());
                }
            }
            if (observed.isEmpty()) {
                observedTickets.remove(queueKey, observed);
            }
        }
        return ids;
    }

    private boolean hasActiveSubscribers(String queueKey, String ticketId) {
        ConcurrentHashMap<String, Set<SseEmitter>> channel = queueSubscribers.get(queueKey);
        if (channel == null) {
            return false;
        }
        Set<SseEmitter> emitters = channel.get(ticketId);
        return emitters != null && !emitters.isEmpty();
    }

    private void markTicketObserved(String queueKey, String ticketId) {
        Instant expiresAt = Instant.now(clock).plus(replayRetention);
        observedTickets.computeIfAbsent(queueKey, k -> new ConcurrentHashMap<>())
                .put(ticketId, expiresAt);
    }

    private void refreshTicketObservationIfPresent(String queueKey, String ticketId) {
        ConcurrentHashMap<String, Instant> observed = observedTickets.get(queueKey);
        if (observed != null && observed.containsKey(ticketId)) {
            observed.put(ticketId, Instant.now(clock).plus(replayRetention));
        }
    }

    private void unobserveTicket(String queueKey, String ticketId) {
        ConcurrentHashMap<String, Instant> observed = observedTickets.get(queueKey);
        if (observed != null) {
            observed.remove(ticketId);
            if (observed.isEmpty()) {
                observedTickets.remove(queueKey, observed);
            }
        }
    }

    private void sweepExpiredTicketObservations() {
        Instant now = Instant.now(clock);
        observedTickets.forEach((queueKey, tickets) -> {
            tickets.forEach((ticketId, expiresAt) -> {
                if (!hasActiveSubscribers(queueKey, ticketId) && now.isAfter(expiresAt)) {
                    tickets.remove(ticketId, expiresAt);
                }
            });
            if (tickets.isEmpty()) {
                observedTickets.remove(queueKey, tickets);
            }
        });
    }

    private boolean isTerminalStatus(TicketStatus status) {
        return status == TicketStatus.COMPLETED || status == TicketStatus.NO_SHOW;
    }

    private void safeCompleteEmitter(SseEmitter emitter, Exception cause) {
        try {
            if (cause instanceof IOException) {
                emitter.completeWithError(cause);
            } else {
                emitter.complete();
            }
        } catch (Exception ignored) {
            // Emitter is already completed or response stream is already closed
        }
    }

    private TicketQueueEventResponse toEvent(String eventType, String reason, TicketResponse snapshot) {
        boolean isCalling = TicketStatus.CALLING.equals(snapshot.getStatus());
        boolean isApproaching = !isCalling && Boolean.TRUE.equals(snapshot.getApproachingTurnAlert());
        String highlightColor = isCalling ? "#EF4444" : (isApproaching ? "#F97316" : null);
        // Staff names are internal PII and must never leak into public SSE frames; only the
        // operator-configured counter label (e.g. "Desk 3") is safe for public display.
        String counterDesk = snapshot.getCounterLabel() != null && !snapshot.getCounterLabel().isBlank()
                ? snapshot.getCounterLabel()
                : null;
        String alertMessage = null;
        if (isCalling) {
            alertMessage = "Số thứ tự [" + snapshot.getTicketCode() + "] xin mời đến "
                    + (counterDesk != null && !counterDesk.isBlank() ? counterDesk : "quầy tiếp nhận");
        } else if (isApproaching) {
            long ahead = snapshot.getPeopleAheadCount() != null ? snapshot.getPeopleAheadCount() : 0L;
            alertMessage = "Sắp đến lượt của bạn! Còn " + ahead + " khách phía trước.";
        }

        return TicketQueueEventResponse.builder()
                .eventType(eventType)
                .reason(reason)
                // Internal DB ticket id, feedback token and token expiry are intentionally omitted
                // from the public SSE contract (privacy: no internal IDs or one-time secrets).
                .ticketCode(snapshot.getTicketCode())
                .status(snapshot.getStatus())
                .currentServingNumber(snapshot.getCurrentServingNumber())
                .queuePosition(snapshot.getQueuePosition())
                .peopleAheadCount(snapshot.getPeopleAheadCount())
                .estimatedWaitMinutes(snapshot.getEstimatedWaitMinutes())
                .approachingTurnAlert(snapshot.getApproachingTurnAlert())
                .highPriorityCall(isCalling)
                .vibrateAlert(isCalling || isApproaching)
                .highlightColor(highlightColor)
                .counterLabel(counterDesk)
                .alertMessage(alertMessage)
                .timestamp(LocalDateTime.now(clock))
                .build();
    }

    private TicketQueueEventResponse withFeedbackIfAuthorized(
            TicketQueueEventResponse baseEvent,
            TicketResponse snapshot,
            boolean authorized
    ) {
        if (!authorized || baseEvent == null || snapshot == null
                || snapshot.getStatus() != TicketStatus.COMPLETED
                || snapshot.getFeedbackToken() == null || snapshot.getFeedbackToken().isBlank()) {
            return baseEvent;
        }
        return TicketQueueEventResponse.builder()
                .eventType(baseEvent.getEventType())
                .reason(baseEvent.getReason())
                .ticketCode(baseEvent.getTicketCode())
                .status(baseEvent.getStatus())
                .currentServingNumber(baseEvent.getCurrentServingNumber())
                .queuePosition(baseEvent.getQueuePosition())
                .peopleAheadCount(baseEvent.getPeopleAheadCount())
                .estimatedWaitMinutes(baseEvent.getEstimatedWaitMinutes())
                .approachingTurnAlert(baseEvent.getApproachingTurnAlert())
                .highPriorityCall(baseEvent.getHighPriorityCall())
                .vibrateAlert(baseEvent.getVibrateAlert())
                .highlightColor(baseEvent.getHighlightColor())
                .counterLabel(baseEvent.getCounterLabel())
                .alertMessage(baseEvent.getAlertMessage())
                .feedbackToken(snapshot.getFeedbackToken())
                .feedbackExpiresAt(snapshot.getFeedbackExpiresAt())
                .timestamp(baseEvent.getTimestamp())
                .build();
    }

    protected SseEmitter createEmitter() {
        return SseResponseHeadersInterceptor.newEmitter(SSE_TIMEOUT_MS);
    }

    private String normalizeTenant(String tenantCode) {
        return tenantCode != null ? tenantCode.trim().toLowerCase() : "";
    }

    private String buildQueueKey(String cleanTenant, String serviceId, LocalDate workDate) {
        return cleanTenant + ":" + serviceId + ":" + workDate;
    }

    private String buildTicketChannelKey(String queueKey, String ticketId) {
        return queueKey + ":" + ticketId;
    }

    private String extractTenantFromQueueKey(String queueKey) {
        if (queueKey == null) {
            return "";
        }
        int sep = queueKey.indexOf(':');
        return sep >= 0 ? queueKey.substring(0, sep) : queueKey;
    }

    /**
     * Redacts a ticket id/code before it reaches application logs, keeping only the last two
     * characters so operators can correlate events without leaking a full identifier.
     */
    static String maskSensitiveId(String value) {
        if (value == null || value.isBlank()) {
            return "***";
        }
        String trimmed = value.trim();
        if (trimmed.length() <= 2) {
            return "***";
        }
        return "***" + trimmed.substring(trimmed.length() - 2);
    }
}
