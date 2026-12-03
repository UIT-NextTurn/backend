package com.nextturn.infrastructure.sse;

import java.util.Objects;

/**
 * Wraps a post-commit fan-out task with the identity of the stream channel it affects, so
 * {@link SseCoalescingExecutor} can park overflow per channel instead of globally. A globally keyed
 * overflow slot would let one tenant's newest task evict every other tenant's pending event.
 */
public final class SseKeyedRunnable implements Runnable {

    private final Object key;
    private final Runnable delegate;

    public SseKeyedRunnable(Object key, Runnable delegate) {
        this.key = key;
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    public Object key() {
        return key;
    }

    @Override
    public void run() {
        delegate.run();
    }
}
