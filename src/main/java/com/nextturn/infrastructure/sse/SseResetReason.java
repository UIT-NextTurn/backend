package com.nextturn.infrastructure.sse;

/**
 * Machine-readable reasons emitted on initial/reset SSE snapshot payloads
 * ({@code INITIAL_DISPLAY} or {@code INITIAL_SNAPSHOT}).
 */
public enum SseResetReason {
    COLD_START,
    REPLAY_GAP,
    SERVER_RESTART,
    CHANNEL_EVICTED,
    WORK_DATE_ROLLOVER
}
