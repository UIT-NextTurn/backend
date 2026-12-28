package com.nextturn.service.queue.impl;

import com.nextturn.dto.queue.LobbyDisplayResponse;
import com.nextturn.dto.queue.LobbyEventResponse;
import com.nextturn.dto.queue.QueueTicketSummaryResponse;
import com.nextturn.entity.TenantQueueTicket;
import com.nextturn.enums.TicketStatus;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer.BufferedEvent;
import com.nextturn.infrastructure.sse.SseCoalescingExecutor;
import com.nextturn.infrastructure.sse.SseHeartbeatExecutor;
import com.nextturn.infrastructure.sse.SseReplayMemoryTracker;
import com.nextturn.infrastructure.sse.SseResetReason;
import com.nextturn.infrastructure.sse.SseResponseHeadersInterceptor;
import com.nextturn.infrastructure.sse.SseSubscriptionHelper;
import com.nextturn.infrastructure.sse.TenantSseConnectionLimiter;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.calendar.TenantCalendarSettingsService;
import com.nextturn.service.queue.TenantLobbySseBroadcaster;
import com.nextturn.service.queue.TenantTicketStateMachine;
import com.nextturn.util.TenantTimeUtils;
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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe SSE broadcaster pushing live Lobby TV announcements and Counter Kanban updates
 * whenever queue ticket states advance (REQ-QC-01..04).
 */
@Component
public class TenantLobbySseBroadcasterImpl implements TenantLobbySseBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(TenantLobbySseBroadcasterImpl.class);
    /**
     * Long-lived emitter (no artificial 30-minute cutoff); dead peers are evicted by periodic heartbeats.
     */
    private static final long SSE_TIMEOUT_MS = 0L;
    private static final Duration DEFAULT_LOBBY_RETENTION = Duration.ofMinutes(10);

    private final ConcurrentHashMap<String, Set<SseEmitter>> lobbySubscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> observedUntil = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> tenantChannels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SseEmitter, LocalDate> emitterWorkDates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SseEmitter, AtomicLong> lastDeliveredSeq = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SseEmitter, Runnable> slotCleanups = new ConcurrentHashMap<>();

    private final TenantQueueTicketRepository ticketRepository;
    private final TenantTicketStateMachine stateMachine;
    private TenantCalendarSettingsService calendarSettingsService;
    private TenantSseConnectionLimiter connectionLimiter;
    private Clock clock = Clock.systemDefaultZone();
    private int replayBufferSize = SseEventReplayBuffer.DEFAULT_MAX_EVENTS_PER_CHANNEL;
    private Duration replayRetention = DEFAULT_LOBBY_RETENTION;
    private SseReplayMemoryTracker replayMemoryTracker = new SseReplayMemoryTracker();
    private SseEventReplayBuffer<LobbyEventResponse> replayBuffer;
    private SseHeartbeatExecutor heartbeatExecutor;
    private SseCoalescingExecutor deliveryExecutor;

    @Autowired
    public TenantLobbySseBroadcasterImpl(
            @Autowired(required = false) TenantQueueTicketRepository ticketRepository,
            @Autowired(required = false) TenantTicketStateMachine stateMachine
    ) {
        this(ticketRepository, stateMachine, Clock.systemDefaultZone(), new SseReplayMemoryTracker());
    }

    public TenantLobbySseBroadcasterImpl(
            TenantQueueTicketRepository ticketRepository,
            TenantTicketStateMachine stateMachine,
            Clock clock,
            SseReplayMemoryTracker replayMemoryTracker
    ) {
        this.ticketRepository = ticketRepository;
        this.stateMachine = stateMachine;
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
    public void setReplayRetentionMinutes(@Value("${nextturn.sse.replay.lobby-ttl-minutes:10}") long ttlMinutes) {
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
    public void setCalendarSettingsService(TenantCalendarSettingsService calendarSettingsService) {
        this.calendarSettingsService = calendarSettingsService;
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
    public SseEmitter subscribe(String tenantCode) {
        return subscribe(tenantCode, null);
    }

    @Override
    public SseEmitter subscribe(String tenantCode, String lastEventId) {
        String key = normalizeTenant(tenantCode);
        if (connectionLimiter != null) {
            connectionLimiter.acquireTenantSlot(key);
        }

        SseEmitter emitter = createEmitter();
        if (connectionLimiter != null) {
            slotCleanups.put(emitter, () -> connectionLimiter.releaseTenantSlot(key));
        }

        LocalDate today = resolveTenantToday(key);
        String channelKey = lobbyChannelKey(key, today);
        recordTenantChannel(key, channelKey);
        markObserved(key);

        Runnable cleanup = () -> removeLobbyEmitter(key, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        SseResetReason rolloverReason = detectWorkDateRollover(key, channelKey, lastEventId);
        SseResetReason effectiveReset = SseSubscriptionHelper.resolveResetReason(
                deliveryExecutor, channelKey, rolloverReason);

        try {
            SseSubscriptionHelper.subscribeWithReplay(
                    emitter,
                    channelKey,
                    lastEventId,
                    effectiveReset,
                    replayBuffer,
                    lastDeliveredSeq,
                    "INITIAL_DISPLAY",
                    reason -> LobbyEventResponse.builder()
                            .eventType("INITIAL_DISPLAY")
                            .reason(reason != null ? reason.name() : null)
                            .display(buildLobbySnapshotWithTenantContext(key, today))
                            .timestamp(LocalDateTime.now(clock))
                            .build(),
                    registered -> {
                        emitterWorkDates.put(registered, today);
                        lobbySubscribers.compute(key, (k, existing) -> {
                            Set<SseEmitter> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
                            set.add(registered);
                            return set;
                        });
                    },
                    cleanup
            );
        } catch (RuntimeException ex) {
            cleanup.run();
            throw ex;
        }
        return emitter;
    }

    private SseResetReason detectWorkDateRollover(String tenantKey, String currentChannelKey, String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank() || !replayBuffer.isSameBootCursor(lastEventId)) {
            return null;
        }
        Set<String> knownChannels = tenantChannels.get(tenantKey);
        if (knownChannels == null || knownChannels.isEmpty()) {
            return null;
        }
        for (String known : knownChannels) {
            if (!known.equals(currentChannelKey) && replayBuffer.hasChannelSequence(known, lastEventId)) {
                return SseResetReason.WORK_DATE_ROLLOVER;
            }
        }
        return null;
    }

    private void removeLobbyEmitter(String key, SseEmitter emitter) {
        lobbySubscribers.computeIfPresent(key, (k, existing) -> {
            existing.remove(emitter);
            return existing.isEmpty() ? null : existing;
        });
        emitterWorkDates.remove(emitter);
        lastDeliveredSeq.remove(emitter);

        Set<SseEmitter> remaining = lobbySubscribers.get(key);
        if (remaining == null || remaining.isEmpty()) {
            observedUntil.put(key, Instant.now(clock).plus(replayRetention));
        }

        Runnable slotRelease = slotCleanups.remove(emitter);
        if (slotRelease != null) {
            slotRelease.run();
        }
    }

    @Override
    public void broadcastLobbyEvent(String tenantCode, String eventType, TenantQueueTicket changedTicket) {
        String key = normalizeTenant(tenantCode);
        Set<SseEmitter> emitters = lobbySubscribers.get(key);
        boolean hasSubscribers = emitters != null && !emitters.isEmpty();
        if (!hasSubscribers && !isWithinObservationWindow(key)) {
            return;
        }

        LocalDate today = resolveTenantToday(key);
        String channelKey = lobbyChannelKey(key, today);
        recordTenantChannel(key, channelKey);

        String previousTenant = TenantContextHolder.getTenantCode();
        try {
            if (!key.isBlank()) {
                TenantContextHolder.setTenantCode(key);
            }
            if (hasSubscribers) {
                rolloverWorkDateIfNeeded(key, emitters, today, channelKey);
            }

            LobbyDisplayResponse snapshot = buildLobbySnapshot(key, today);
            LocalDateTime now = LocalDateTime.now(clock);
            QueueTicketSummaryResponse card = toSummaryCard(changedTicket, now);
            String announcement = buildAnnouncement(eventType, changedTicket);

            LobbyEventResponse payload = LobbyEventResponse.builder()
                    .eventType(eventType)
                    .ticket(card)
                    .display(snapshot)
                    .announcementMessage(announcement)
                    .timestamp(now)
                    .build();

            BufferedEvent<LobbyEventResponse> recorded = replayBuffer.record(channelKey, eventType, payload);
            Set<SseEmitter> currentEmitters = lobbySubscribers.get(key);
            if (currentEmitters == null || currentEmitters.isEmpty()) {
                return;
            }

            for (SseEmitter emitter : currentEmitters) {
                if (!sendLiveEventIfNewer(emitter, recorded)) {
                    removeLobbyEmitter(key, emitter);
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.QUEUE, "lobby_sse_broadcast")
                    .outcome(LogOutcome.DEGRADED)
                    .tenant(key)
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

    private void rolloverWorkDateIfNeeded(
            String tenantKey,
            Set<SseEmitter> emitters,
            LocalDate today,
            String currentChannelKey
    ) {
        for (SseEmitter emitter : emitters) {
            LocalDate subscribedDate = emitterWorkDates.get(emitter);
            if (subscribedDate == null || subscribedDate.equals(today)) {
                continue;
            }
            recordTenantChannel(tenantKey, currentChannelKey);
            BufferedEvent<LobbyEventResponse> snapshotMeta = replayBuffer.allocateSnapshot(currentChannelKey);
            LobbyDisplayResponse freshSnapshot = buildLobbySnapshotWithTenantContext(tenantKey, today);
            LobbyEventResponse payload = LobbyEventResponse.builder()
                    .eventType("INITIAL_DISPLAY")
                    .reason(SseResetReason.WORK_DATE_ROLLOVER.name())
                    .display(freshSnapshot)
                    .timestamp(LocalDateTime.now(clock))
                    .build();
            synchronized (emitter) {
                if (!SseSubscriptionHelper.sendFrame(emitter, "INITIAL_DISPLAY", snapshotMeta.eventId(), payload, false)) {
                    removeLobbyEmitter(tenantKey, emitter);
                    continue;
                }
                emitterWorkDates.put(emitter, today);
                AtomicLong tracker = lastDeliveredSeq.get(emitter);
                if (tracker != null) {
                    tracker.set(snapshotMeta.sequence());
                }
            }
        }
    }

    private boolean sendLiveEventIfNewer(SseEmitter emitter, BufferedEvent<LobbyEventResponse> event) {
        String eventName = event.eventName() != null ? event.eventName()
                : (event.payload() != null ? event.payload().getEventType() : "lobby-update");
        return SseSubscriptionHelper.deliverLiveIfNewer(emitter, lastDeliveredSeq, eventName, event);
    }

    private LocalDate resolveTenantToday(String tenantCode) {
        if (calendarSettingsService == null) {
            return LocalDate.now(clock);
        }
        String previousTenant = TenantContextHolder.getTenantCode();
        try {
            if (tenantCode != null && !tenantCode.isBlank()) {
                TenantContextHolder.setTenantCode(tenantCode);
            }
            ZoneId tenantZone = TenantTimeUtils.resolveTenantZoneId(calendarSettingsService);
            return LocalDate.now(clock.withZone(tenantZone));
        } finally {
            if (previousTenant != null) {
                TenantContextHolder.setTenantCode(previousTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    private LobbyDisplayResponse buildLobbySnapshotWithTenantContext(String tenantCode, LocalDate workDate) {
        String previousTenant = TenantContextHolder.getTenantCode();
        try {
            if (!tenantCode.isBlank()) {
                TenantContextHolder.setTenantCode(tenantCode);
            }
            return buildLobbySnapshot(tenantCode, workDate);
        } finally {
            if (previousTenant != null) {
                TenantContextHolder.setTenantCode(previousTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    private LobbyDisplayResponse buildLobbySnapshot(String tenantCode, LocalDate workDate) {
        LocalDateTime now = LocalDateTime.now(clock);
        if (ticketRepository == null) {
            return LobbyDisplayResponse.builder()
                    .tenantCode(tenantCode)
                    .workDate(workDate)
                    .callingTickets(List.of())
                    .servingTickets(List.of())
                    .generatedAt(now)
                    .build();
        }
        List<TenantQueueTicket> active = ticketRepository.findActiveLobbyTicketsByWorkDate(workDate);
        List<QueueTicketSummaryResponse> calling = active.stream()
                .filter(t -> t.getStatus() == TicketStatus.CALLING)
                .map(t -> toSummaryCard(t, now))
                .toList();
        List<QueueTicketSummaryResponse> serving = active.stream()
                .filter(t -> t.getStatus() == TicketStatus.SERVING)
                .map(t -> toSummaryCard(t, now))
                .toList();

        return LobbyDisplayResponse.builder()
                .tenantCode(tenantCode)
                .workDate(workDate)
                .callingTickets(calling)
                .servingTickets(serving)
                .generatedAt(now)
                .build();
    }

    private QueueTicketSummaryResponse toSummaryCard(TenantQueueTicket t, LocalDateTime now) {
        if (t == null) {
            return null;
        }
        long waitMins = stateMachine != null
                ? stateMachine.computeWaitingMinutes(t, now)
                : (t.getIssuedAt() != null ? Math.max(0L, Duration.between(t.getIssuedAt(), now).toMinutes()) : 0L);
        long score = stateMachine != null ? stateMachine.computePriorityScore(t, now) : 0L;

        // Public lobby frame: only display-safe fields are populated. Internal DB identifiers,
        // customer PII (name/phone) and staff/provider identities are intentionally omitted.
        return QueueTicketSummaryResponse.builder()
                .ticketCode(t.getTicketCode())
                .sequenceNumber(t.getSequenceNumber())
                .serviceCode(t.getService() != null ? t.getService().getServiceCode() : null)
                .serviceName(t.getService() != null ? t.getService().getServiceName() : null)
                .customerType(t.getCustomerType())
                .status(t.getStatus())
                .priorityScore(score)
                .waitingMinutes(waitMins)
                .recallCount(t.getRecallCount())
                .version(t.getVersion())
                .autoCompleted(t.getAutoCompleted())
                .counterLabel(t.getCounterLabel())
                .issuedAt(t.getIssuedAt())
                .calledAt(t.getCalledAt())
                .servedAt(t.getServedAt())
                .completedAt(t.getCompletedAt())
                .build();
    }

    private String buildAnnouncement(String eventType, TenantQueueTicket ticket) {
        if (ticket == null) {
            return null;
        }
        if ("TICKET_CALLED".equals(eventType) || "TICKET_RECALLED".equals(eventType)) {
            // Never announce staff names; fall back to a generic public label.
            String desk = (ticket.getCounterLabel() != null && !ticket.getCounterLabel().isBlank())
                    ? ticket.getCounterLabel()
                    : "quầy tiếp nhận";
            return String.format("Mời quý khách số %s đến %s để làm thủ tục tiếp nhận.", ticket.getTicketCode(), desk);
        }
        return null;
    }

    @Override
    public int sendHeartbeats() {
        replayBuffer.sweepExpiredChannels();
        sweepExpiredObservationWindows();

        List<Runnable> heartbeatTasks = new ArrayList<>();
        AtomicInteger sent = new AtomicInteger(0);

        for (Map.Entry<String, Set<SseEmitter>> entry : lobbySubscribers.entrySet()) {
            String key = entry.getKey();
            Set<SseEmitter> emitters = entry.getValue();
            if (emitters == null || emitters.isEmpty()) {
                continue;
            }
            LocalDate today = resolveTenantToday(key);
            rolloverWorkDateIfNeeded(key, emitters, today, lobbyChannelKey(key, today));
            for (SseEmitter emitter : emitters) {
                heartbeatTasks.add(() -> {
                    if (sendHeartbeat(emitter, key)) {
                        sent.incrementAndGet();
                    } else {
                        removeLobbyEmitter(key, emitter);
                    }
                });
            }
        }

        if (heartbeatExecutor != null && !heartbeatTasks.isEmpty()) {
            heartbeatExecutor.sendAll(heartbeatTasks);
        } else {
            heartbeatTasks.forEach(Runnable::run);
        }
        return sent.get();
    }

    private boolean sendHeartbeat(SseEmitter emitter, String tenantKey) {
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            }
            return true;
        } catch (Exception ex) {
            LogContract.debug(log, LogDomain.QUEUE, "lobby_sse_heartbeat_evict")
                    .outcome(LogOutcome.DEGRADED)
                    .tenant(tenantKey)
                    .cause(ex)
                    .emit();
            safeCompleteEmitter(emitter, ex);
            return false;
        }
    }

    private void markObserved(String tenantKey) {
        observedUntil.put(tenantKey, Instant.now(clock).plus(replayRetention));
    }

    private boolean isWithinObservationWindow(String tenantKey) {
        Instant expiresAt = observedUntil.get(tenantKey);
        if (expiresAt == null) {
            return false;
        }
        if (Instant.now(clock).isAfter(expiresAt)) {
            observedUntil.remove(tenantKey, expiresAt);
            return false;
        }
        return true;
    }

    private void sweepExpiredObservationWindows() {
        Instant now = Instant.now(clock);
        observedUntil.forEach((tenantKey, expiresAt) -> {
            Set<SseEmitter> active = lobbySubscribers.get(tenantKey);
            if ((active == null || active.isEmpty()) && now.isAfter(expiresAt)) {
                observedUntil.remove(tenantKey, expiresAt);
            }
        });
    }

    private void recordTenantChannel(String tenantKey, String channelKey) {
        tenantChannels.compute(tenantKey, (k, existing) -> {
            Set<String> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
            set.add(channelKey);
            return set;
        });
    }

    private String lobbyChannelKey(String tenantKey, LocalDate workDate) {
        return tenantKey + ":" + workDate;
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

    protected SseEmitter createEmitter() {
        return SseResponseHeadersInterceptor.newEmitter(SSE_TIMEOUT_MS);
    }

    private String normalizeTenant(String tenantCode) {
        return tenantCode != null ? tenantCode.trim().toLowerCase() : "";
    }
}
