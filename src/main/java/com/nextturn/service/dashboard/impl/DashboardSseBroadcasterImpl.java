package com.nextturn.service.dashboard.impl;

import com.nextturn.dto.dashboard.DashboardSseEventResponse;
import com.nextturn.dto.dashboard.PlatformDashboardOverviewResponse;
import com.nextturn.dto.dashboard.TenantDashboardOverviewResponse;
import com.nextturn.exception.auth.AuthErrorCode;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.infrastructure.multitenancy.TenantContextHolder;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer;
import com.nextturn.infrastructure.sse.SseEventReplayBuffer.BufferedEvent;
import com.nextturn.infrastructure.sse.SseCoalescingExecutor;
import com.nextturn.infrastructure.sse.SseHeartbeatExecutor;
import com.nextturn.infrastructure.sse.SseReplayMemoryTracker;
import com.nextturn.infrastructure.sse.SseResponseHeadersInterceptor;
import com.nextturn.infrastructure.sse.SseSubscriptionHelper;
import com.nextturn.infrastructure.sse.TenantSseConnectionLimiter;
import com.nextturn.service.dashboard.DashboardSseBroadcaster;
import com.nextturn.service.dashboard.DashboardStreamSessionService;
import com.nextturn.service.dashboard.PlatformDashboardService;
import com.nextturn.service.dashboard.TenantDashboardService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe SSE registry pushing real-time KPI snapshots to Tenant Operations Dashboards
 * and Central Superadmin Platform Dashboards without page reload (REQ-DASHBOARD-01, REQ-DASHBOARD-05).
 */
@Component
public class DashboardSseBroadcasterImpl implements DashboardSseBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(DashboardSseBroadcasterImpl.class);
    /**
     * Long-lived emitter (no artificial 30-minute cutoff); dead peers are evicted by periodic heartbeats.
     */
    private static final long SSE_TIMEOUT_MS = 0L;
    private static final Duration DEFAULT_DASHBOARD_RETENTION = Duration.ofMinutes(5);
    private static final String PLATFORM_CHANNEL_KEY = "platform";
    private static final String STREAM_SESSION_ID_CLAIM = "stream_session_id";

    private final ConcurrentHashMap<String, Set<SseEmitter>> tenantEmitters = new ConcurrentHashMap<>();
    private final Set<SseEmitter> platformEmitters = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Instant> observedTenantsUntil = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> observedPlatformUntil = new AtomicReference<>();
    private final ConcurrentHashMap<SseEmitter, AtomicLong> lastDeliveredSeq = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SseEmitter, Runnable> slotCleanups = new ConcurrentHashMap<>();
    /** {@code (sessionId, userId)} captured from the handshake authentication, keyed by emitter. */
    private final ConcurrentHashMap<SseEmitter, EmitterSessionBinding> emitterSessions = new ConcurrentHashMap<>();

    private final TenantDashboardService tenantDashboardService;
    private final PlatformDashboardService platformDashboardService;
    private TenantSseConnectionLimiter connectionLimiter;
    private Clock clock = Clock.systemDefaultZone();
    private int replayBufferSize = SseEventReplayBuffer.DEFAULT_MAX_EVENTS_PER_CHANNEL;
    private Duration replayRetention = DEFAULT_DASHBOARD_RETENTION;
    private SseReplayMemoryTracker replayMemoryTracker = new SseReplayMemoryTracker();
    private SseEventReplayBuffer<DashboardSseEventResponse> tenantReplayBuffer;
    private SseEventReplayBuffer<DashboardSseEventResponse> platformReplayBuffer;
    private SseHeartbeatExecutor heartbeatExecutor;
    private DashboardStreamSessionService streamSessionService;
    private SseCoalescingExecutor deliveryExecutor;

    @Autowired
    public DashboardSseBroadcasterImpl(
            @Autowired(required = false) TenantDashboardService tenantDashboardService,
            @Autowired(required = false) PlatformDashboardService platformDashboardService
    ) {
        this(tenantDashboardService, platformDashboardService, Clock.systemDefaultZone(), new SseReplayMemoryTracker());
    }

    public DashboardSseBroadcasterImpl(
            TenantDashboardService tenantDashboardService,
            PlatformDashboardService platformDashboardService,
            Clock clock,
            SseReplayMemoryTracker replayMemoryTracker
    ) {
        this.tenantDashboardService = tenantDashboardService;
        this.platformDashboardService = platformDashboardService;
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
        this.replayMemoryTracker = replayMemoryTracker != null ? replayMemoryTracker : new SseReplayMemoryTracker();
        rebuildReplayBuffers();
    }

    @Autowired(required = false)
    public void setConnectionLimiter(TenantSseConnectionLimiter connectionLimiter) {
        this.connectionLimiter = connectionLimiter;
    }

    @Autowired(required = false)
    public void setReplayBufferSize(@Value("${nextturn.sse.replay.buffer-size:100}") int replayBufferSize) {
        this.replayBufferSize = replayBufferSize;
        rebuildReplayBuffers();
    }

    @Autowired(required = false)
    public void setReplayRetentionMinutes(@Value("${nextturn.sse.replay.dashboard-ttl-minutes:5}") long ttlMinutes) {
        this.replayRetention = Duration.ofMinutes(Math.max(1L, ttlMinutes));
        rebuildReplayBuffers();
    }

    @Autowired(required = false)
    public void setReplayMemoryTracker(SseReplayMemoryTracker replayMemoryTracker) {
        if (replayMemoryTracker != null) {
            this.replayMemoryTracker = replayMemoryTracker;
            rebuildReplayBuffers();
        }
    }

    @Autowired(required = false)
    public void setClock(Clock clock) {
        if (clock != null) {
            this.clock = clock;
            rebuildReplayBuffers();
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

    /**
     * Optional registry used to honour {@code SESSION_REVOKED} on open connections within one heartbeat tick.
     */
    @Autowired(required = false)
    public void setStreamSessionService(DashboardStreamSessionService streamSessionService) {
        this.streamSessionService = streamSessionService;
    }

    private void rebuildReplayBuffers() {
        this.tenantReplayBuffer = new SseEventReplayBuffer<>(replayBufferSize, replayRetention, clock, replayMemoryTracker);
        this.platformReplayBuffer = new SseEventReplayBuffer<>(replayBufferSize, replayRetention, clock, replayMemoryTracker);
    }

    @Override
    public SseEmitter subscribeTenantOverview(String tenantCode) {
        return subscribeTenantOverview(tenantCode, null);
    }

    @Override
    public SseEmitter subscribeTenantOverview(String tenantCode, String lastEventId) {
        String key = tenantCode != null ? tenantCode.trim().toLowerCase() : "default";
        if (connectionLimiter != null) {
            connectionLimiter.acquireTenantSlot(key);
        }

        SseEmitter emitter = createEmitter();
        if (connectionLimiter != null) {
            slotCleanups.put(emitter, () -> connectionLimiter.releaseTenantSlot(key));
        }

        markTenantObserved(key);
        Runnable cleanup = () -> removeTenantEmitter(key, emitter);
        registerCleanup(emitter, cleanup);

        if (tenantDashboardService == null) {
            synchronized (emitter) {
                lastDeliveredSeq.put(emitter, new AtomicLong(0L));
                captureEmitterSession(emitter);
                registerTenantEmitter(key, emitter);
            }
            return emitter;
        }

        try {
            SseSubscriptionHelper.subscribeWithReplay(
                    emitter,
                    key,
                    lastEventId,
                    SseSubscriptionHelper.resolveResetReason(deliveryExecutor, key, null),
                    tenantReplayBuffer,
                    lastDeliveredSeq,
                    "INITIAL_SNAPSHOT",
                    reason -> DashboardSseEventResponse.builder()
                            .eventType("INITIAL_SNAPSHOT")
                            .reason(reason != null ? reason.name() : null)
                            .scope("TENANT")
                            .tenantCode(key)
                            .occurredAt(LocalDateTime.now(clock))
                            .tenantOverview(tenantDashboardService.getOverview())
                            .build(),
                    registered -> registerTenantEmitter(key, registered),
                    cleanup
            );
        } catch (RuntimeException ex) {
            cleanup.run();
            throw ex;
        }
        return emitter;
    }

    @Override
    public SseEmitter subscribePlatformOverview() {
        return subscribePlatformOverview(null);
    }

    @Override
    public SseEmitter subscribePlatformOverview(String lastEventId) {
        if (connectionLimiter != null) {
            connectionLimiter.acquirePlatformSlot();
        }

        SseEmitter emitter = createEmitter();
        if (connectionLimiter != null) {
            slotCleanups.put(emitter, connectionLimiter::releasePlatformSlot);
        }

        markPlatformObserved();
        Runnable cleanup = () -> removePlatformEmitter(emitter);
        registerCleanup(emitter, cleanup);

        if (platformDashboardService == null) {
            synchronized (emitter) {
                lastDeliveredSeq.put(emitter, new AtomicLong(0L));
                captureEmitterSession(emitter);
                platformEmitters.add(emitter);
            }
            return emitter;
        }

        try {
            SseSubscriptionHelper.subscribeWithReplay(
                    emitter,
                    PLATFORM_CHANNEL_KEY,
                    lastEventId,
                    SseSubscriptionHelper.resolveResetReason(deliveryExecutor, PLATFORM_CHANNEL_KEY, null),
                    platformReplayBuffer,
                    lastDeliveredSeq,
                    "INITIAL_SNAPSHOT",
                    reason -> DashboardSseEventResponse.builder()
                            .eventType("INITIAL_SNAPSHOT")
                            .reason(reason != null ? reason.name() : null)
                            .scope("PLATFORM")
                            .occurredAt(LocalDateTime.now(clock))
                            .platformOverview(platformDashboardService.getPlatformOverview(7))
                            .build(),
                    registered -> registerPlatformEmitter(registered),
                    cleanup
            );
        } catch (RuntimeException ex) {
            cleanup.run();
            throw ex;
        }
        return emitter;
    }

    @Override
    public void broadcastTenantOverviewUpdate(String tenantCode, String eventType) {
        if (tenantDashboardService == null || tenantCode == null || tenantCode.isBlank()) {
            return;
        }
        String key = tenantCode.trim().toLowerCase();
        Set<SseEmitter> listeners = tenantEmitters.get(key);
        boolean hasSubscribers = listeners != null && !listeners.isEmpty();
        if (!hasSubscribers && !isTenantObserved(key)) {
            return;
        }
        String prevTenant = TenantContextHolder.getTenantCode();
        try {
            TenantContextHolder.setTenantCode(key);
            TenantDashboardOverviewResponse snapshot = tenantDashboardService.getOverview();
            DashboardSseEventResponse payload = DashboardSseEventResponse.builder()
                    .eventType(eventType)
                    .scope("TENANT")
                    .tenantCode(key)
                    .occurredAt(LocalDateTime.now(clock))
                    .tenantOverview(snapshot)
                    .build();
            BufferedEvent<DashboardSseEventResponse> recorded = tenantReplayBuffer.record(key, eventType, payload);
            Set<SseEmitter> currentListeners = tenantEmitters.get(key);
            if (currentListeners == null || currentListeners.isEmpty()) {
                return;
            }
            for (SseEmitter emitter : currentListeners) {
                if (!SseSubscriptionHelper.deliverLiveIfNewer(emitter, lastDeliveredSeq, eventType, recorded)) {
                    removeTenantEmitter(key, emitter);
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.DASHBOARD, "tenant_sse_broadcast")
                    .outcome(LogOutcome.DEGRADED)
                    .tenant(key)
                    .cause(ex)
                    .emit();
        } finally {
            if (prevTenant != null) {
                TenantContextHolder.setTenantCode(prevTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    @Override
    public void broadcastPlatformOverviewUpdate(String eventType) {
        if (platformDashboardService == null) {
            return;
        }
        boolean hasSubscribers = !platformEmitters.isEmpty();
        if (!hasSubscribers && !isPlatformObserved()) {
            return;
        }
        String prevTenant = TenantContextHolder.getTenantCode();
        try {
            TenantContextHolder.clear();
            PlatformDashboardOverviewResponse snapshot = platformDashboardService.getPlatformOverview(7);
            DashboardSseEventResponse payload = DashboardSseEventResponse.builder()
                    .eventType(eventType)
                    .scope("PLATFORM")
                    .occurredAt(LocalDateTime.now(clock))
                    .platformOverview(snapshot)
                    .build();
            BufferedEvent<DashboardSseEventResponse> recorded =
                    platformReplayBuffer.record(PLATFORM_CHANNEL_KEY, eventType, payload);
            if (platformEmitters.isEmpty()) {
                return;
            }
            for (SseEmitter emitter : platformEmitters) {
                if (!SseSubscriptionHelper.deliverLiveIfNewer(emitter, lastDeliveredSeq, eventType, recorded)) {
                    removePlatformEmitter(emitter);
                }
            }
        } catch (Exception ex) {
            LogContract.warn(log, LogDomain.DASHBOARD, "platform_sse_broadcast")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
        } finally {
            if (prevTenant != null) {
                TenantContextHolder.setTenantCode(prevTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    @Override
    public int sendHeartbeats() {
        tenantReplayBuffer.sweepExpiredChannels();
        platformReplayBuffer.sweepExpiredChannels();
        sweepExpiredObservations();

        List<Runnable> heartbeatTasks = new ArrayList<>();
        AtomicInteger sent = new AtomicInteger(0);
        for (Map.Entry<String, Set<SseEmitter>> entry : tenantEmitters.entrySet()) {
            String key = entry.getKey();
            Set<SseEmitter> listeners = entry.getValue();
            if (listeners == null || listeners.isEmpty()) {
                continue;
            }
            for (SseEmitter emitter : listeners) {
                heartbeatTasks.add(() -> {
                    if (sendHeartbeat(emitter, key)) {
                        sent.incrementAndGet();
                    } else {
                        removeTenantEmitter(key, emitter);
                    }
                });
            }
        }
        for (SseEmitter emitter : platformEmitters) {
            heartbeatTasks.add(() -> {
                if (sendHeartbeat(emitter, PLATFORM_CHANNEL_KEY)) {
                    sent.incrementAndGet();
                } else {
                    removePlatformEmitter(emitter);
                }
            });
        }

        if (heartbeatExecutor != null && !heartbeatTasks.isEmpty()) {
            heartbeatExecutor.sendAll(heartbeatTasks);
        } else {
            heartbeatTasks.forEach(Runnable::run);
        }
        return sent.get();
    }

    private boolean sendHeartbeat(SseEmitter emitter, String scopeKey) {
        try {
            EmitterSessionBinding binding = emitterSessions.get(emitter);
            if (streamSessionService != null && binding != null
                    && (isBindingRevoked(binding) || isBindingExpired(binding))) {
                return evictRevokedEmitter(emitter, scopeKey, binding);
            }
            synchronized (emitter) {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            }
            return true;
        } catch (Exception ex) {
            LogContract.debug(log, LogDomain.DASHBOARD, "dashboard_sse_heartbeat_evict")
                    .outcome(LogOutcome.DEGRADED)
                    .tenant(scopeKey)
                    .cause(ex)
                    .emit();
            safeCompleteEmitter(emitter);
            return false;
        }
    }

    /**
     * True when the dashboard stream session behind this emitter was explicitly revoked, or its user was
     * revoked (logout, suspension). A merely expired identifier is not treated as an explicit revocation.
     */
    private boolean isBindingRevoked(EmitterSessionBinding binding) {
        try {
            return streamSessionService.isSessionRevoked(binding.sessionId(), binding.userId());
        } catch (RuntimeException ex) {
            // Fail open for one tick: revocation is re-evaluated on the next heartbeat.
            LogContract.warn(log, LogDomain.SECURITY, "dashboard_sse_revocation_check")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
            return false;
        }
    }

    /**
     * True when the dashboard stream session behind this emitter has passed its idle or absolute expiry,
     * so an already-open stream cannot outlive the 30-minute idle window or 10-hour absolute cap.
     */
    private boolean isBindingExpired(EmitterSessionBinding binding) {
        try {
            return streamSessionService.isSessionExpired(binding.sessionId());
        } catch (RuntimeException ex) {
            // Fail open for one tick: expiry is re-evaluated on the next heartbeat.
            LogContract.warn(log, LogDomain.SECURITY, "dashboard_sse_expiry_check")
                    .outcome(LogOutcome.DEGRADED)
                    .cause(ex)
                    .emit();
            return false;
        }
    }

    /**
     * Pushes a terminal {@code error}/{@code SESSION_REVOKED} frame so the browser stops reconnecting with
     * the dead cookie, then completes the emitter and returns {@code false} so the registry releases its slot.
     */
    private boolean evictRevokedEmitter(SseEmitter emitter, String scopeKey, EmitterSessionBinding binding) {
        synchronized (emitter) {
            try {
                emitter.send(SseEmitter.event()
                        .name("SESSION_REVOKED")
                        .data(Map.of(
                                "errorCode", AuthErrorCode.SESSION_REVOKED.code(),
                                "reason", "SESSION_REVOKED"
                        )));
            } catch (Exception ex) {
                LogContract.debug(log, LogDomain.DASHBOARD, "dashboard_sse_session_revoked_delivery")
                        .outcome(LogOutcome.DEGRADED)
                        .tenant(scopeKey)
                        .cause(ex)
                        .emit();
            }
        }
        LogContract.info(log, LogDomain.SECURITY, "dashboard_sse_session_revoked")
                .outcome(LogOutcome.SUCCESS)
                .tenant(PLATFORM_CHANNEL_KEY.equals(scopeKey) ? null : scopeKey)
                .field("subject", binding.userId())
                .emit();
        safeCompleteEmitter(emitter);
        return false;
    }

    private void captureEmitterSession(SseEmitter emitter) {
        if (streamSessionService == null) {
            return;
        }
        EmitterSessionBinding binding = resolveEmitterSession();
        if (binding != null) {
            emitterSessions.put(emitter, binding);
        }
    }

    /**
     * Reads {@code (stream_session_id claim, subject)} from the handshake authentication. Bearer-JWT and
     * unauthenticated callers carry no stream session claim and therefore are never session-bound.
     */
    private static EmitterSessionBinding resolveEmitterSession() {
        try {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication == null || !authentication.isAuthenticated()
                    || "anonymousUser".equals(authentication.getPrincipal())) {
                return null;
            }
            if (authentication instanceof JwtAuthenticationToken jwtAuthentication) {
                Jwt jwt = jwtAuthentication.getToken();
                String sessionId = jwt.getClaimAsString(STREAM_SESSION_ID_CLAIM);
                String userId = jwt.getSubject();
                return (sessionId != null && !sessionId.isBlank())
                        ? new EmitterSessionBinding(sessionId, userId)
                        : null;
            }
            return null;
        } catch (RuntimeException ex) {
            // Never let identity capture break a subscriber handshake.
            return null;
        }
    }

    private void safeCompleteEmitter(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // Emitter is already completed or response stream is already closed
        }
    }

    private void registerTenantEmitter(String key, SseEmitter emitter) {
        tenantEmitters.compute(key, (k, existing) -> {
            Set<SseEmitter> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
            set.add(emitter);
            return set;
        });
        captureEmitterSession(emitter);
    }

    private void registerPlatformEmitter(SseEmitter emitter) {
        platformEmitters.add(emitter);
        captureEmitterSession(emitter);
    }

    private void removeTenantEmitter(String key, SseEmitter emitter) {
        tenantEmitters.computeIfPresent(key, (k, existing) -> {
            existing.remove(emitter);
            return existing.isEmpty() ? null : existing;
        });
        lastDeliveredSeq.remove(emitter);
        emitterSessions.remove(emitter);

        Set<SseEmitter> remaining = tenantEmitters.get(key);
        if (remaining == null || remaining.isEmpty()) {
            observedTenantsUntil.put(key, Instant.now(clock).plus(replayRetention));
        }
        releaseSlotOnly(emitter);
    }

    private void removePlatformEmitter(SseEmitter emitter) {
        platformEmitters.remove(emitter);
        lastDeliveredSeq.remove(emitter);
        emitterSessions.remove(emitter);
        if (platformEmitters.isEmpty() && observedPlatformUntil.get() != null) {
            observedPlatformUntil.set(Instant.now(clock).plus(replayRetention));
        }
        releaseSlotOnly(emitter);
    }

    private void releaseSlotOnly(SseEmitter emitter) {
        Runnable slotRelease = slotCleanups.remove(emitter);
        if (slotRelease != null) {
            slotRelease.run();
        }
    }

    private void markTenantObserved(String key) {
        observedTenantsUntil.put(key, Instant.now(clock).plus(replayRetention));
    }

    private boolean isTenantObserved(String key) {
        Instant expiresAt = observedTenantsUntil.get(key);
        if (expiresAt == null) {
            return false;
        }
        if (Instant.now(clock).isAfter(expiresAt)) {
            observedTenantsUntil.remove(key, expiresAt);
            return false;
        }
        return true;
    }

    private void markPlatformObserved() {
        observedPlatformUntil.set(Instant.now(clock).plus(replayRetention));
    }

    private boolean isPlatformObserved() {
        Instant expiresAt = observedPlatformUntil.get();
        if (expiresAt == null) {
            return false;
        }
        if (Instant.now(clock).isAfter(expiresAt)) {
            observedPlatformUntil.compareAndSet(expiresAt, null);
            return false;
        }
        return true;
    }

    private void sweepExpiredObservations() {
        Instant now = Instant.now(clock);
        observedTenantsUntil.forEach((key, expiresAt) -> {
            Set<SseEmitter> active = tenantEmitters.get(key);
            if ((active == null || active.isEmpty()) && now.isAfter(expiresAt)) {
                observedTenantsUntil.remove(key, expiresAt);
            }
        });
        Instant platformExp = observedPlatformUntil.get();
        if (platformExp != null && platformEmitters.isEmpty() && now.isAfter(platformExp)) {
            observedPlatformUntil.compareAndSet(platformExp, null);
        }
    }

    protected SseEmitter createEmitter() {
        return SseResponseHeadersInterceptor.newEmitter(SSE_TIMEOUT_MS);
    }

    private void registerCleanup(SseEmitter emitter, Runnable cleanup) {
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
    }

    /**
     * Identity of the dashboard stream behind an open emitter.
     *
     * @param sessionId opaque {@code nt_stream_session} identifier (never logged)
     * @param userId    bound subject, used for user-wide revocation markers
     */
    private record EmitterSessionBinding(String sessionId, String userId) {
    }
}


