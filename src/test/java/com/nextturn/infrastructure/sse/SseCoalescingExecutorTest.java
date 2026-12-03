package com.nextturn.infrastructure.sse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SseCoalescingExecutorTest {

    private ThreadPoolTaskExecutor delegate;
    private SseCoalescingExecutor executor;

    @BeforeEach
    void setUp() {
        delegate = new ThreadPoolTaskExecutor();
        delegate.setCorePoolSize(1);
        delegate.setMaxPoolSize(1);
        delegate.setQueueCapacity(1);
        delegate.setThreadNamePrefix("coalesce-test-");
        delegate.setWaitForTasksToCompleteOnShutdown(false);
        delegate.setRejectedExecutionHandler((task, pool) -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        });
        delegate.initialize();
        executor = SseCoalescingExecutor.wrap(delegate, task -> SseCoalescingExecutor.GLOBAL_KEY);
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    @Test
    @DisplayName("Saturated pool coalesces overflow to the newest pending task instead of dropping it")
    void saturatedPool_keepsNewestTask() throws Exception {
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        List<String> executed = new CopyOnWriteArrayList<>();

        // Occupy the single worker.
        delegate.execute(() -> {
            started.countDown();
            await(blocker);
        });
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

        // Fill the single queue slot with the first real task.
        executor.execute(() -> executed.add("first"));
        // Subsequent submissions are rejected by the pool -> coalesced.
        executor.execute(() -> executed.add("second"));
        executor.execute(() -> executed.add("third"));

        assertThat(executor.getCoalescedCount()).isGreaterThanOrEqualTo(1);
        assertThat(executor.getPendingKeyCount()).isEqualTo(1);

        blocker.countDown();

        // Allow drain + flush cycles to complete.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline && (executed.size() < 2)) {
            Thread.sleep(20);
        }

        assertThat(executed).contains("first");
        assertThat(executed).contains("third");
        assertThat(executed).doesNotContain("second");
    }

    @Test
    @DisplayName("Under capacity tasks run normally with no coalescing")
    void underCapacity_noCoalescing() throws Exception {
        List<String> executed = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            String v = "t" + i;
            executor.execute(() -> {
                executed.add(v);
                done.countDown();
            });
        }
        assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(executed).containsExactlyInAnyOrder("t0", "t1");
        assertThat(executor.getCoalescedCount()).isZero();
        assertThat(executor.getRejectedCount()).isZero();
    }

    @Test
    @DisplayName("Non-coalescing default key still preserves the newest state")
    void defaultKey_lastWriterWins() throws Exception {
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger latestValue = new AtomicInteger(-1);
        List<Integer> executedValues = new CopyOnWriteArrayList<>();

        delegate.execute(() -> {
            started.countDown();
            await(blocker);
        });
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

        executor.execute(() -> executedValues.add(-2)); // fills queue
        for (int i = 0; i < 10; i++) {
            int value = i;
            executor.execute(() -> {
                latestValue.set(value);
                executedValues.add(value);
            });
        }
        blocker.countDown();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline && latestValue.get() != 9) {
            Thread.sleep(20);
        }
        assertThat(latestValue.get()).isEqualTo(9);
    }

    @Test
    @DisplayName("Per-key coalescing keeps one pending task per channel instead of a single global slot")
    void perKeyCoalescing_keepsNewestPerChannel() throws Exception {
        ThreadPoolTaskExecutor keyed = new ThreadPoolTaskExecutor();
        keyed.setCorePoolSize(1);
        keyed.setMaxPoolSize(1);
        keyed.setQueueCapacity(1);
        keyed.setThreadNamePrefix("coalesce-keyed-");
        keyed.setWaitForTasksToCompleteOnShutdown(false);
        keyed.setRejectedExecutionHandler((task, pool) -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        });
        keyed.initialize();
        SseCoalescingExecutor keyedExecutor = SseCoalescingExecutor.wrap(
                keyed, task -> task instanceof SseKeyedRunnable k ? k.key() : SseCoalescingExecutor.GLOBAL_KEY);
        try {
            CountDownLatch blocker = new CountDownLatch(1);
            CountDownLatch started = new CountDownLatch(1);
            List<String> executed = new CopyOnWriteArrayList<>();

            keyed.execute(() -> {
                started.countDown();
                await(blocker);
            });
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            keyedExecutor.execute(new SseKeyedRunnable("fill", () -> executed.add("fill")));

            keyedExecutor.execute(new SseKeyedRunnable("channel-a", () -> executed.add("a1")));
            keyedExecutor.execute(new SseKeyedRunnable("channel-a", () -> executed.add("a2")));
            keyedExecutor.execute(new SseKeyedRunnable("channel-b", () -> executed.add("b1")));
            keyedExecutor.execute(new SseKeyedRunnable("channel-b", () -> executed.add("b2")));

            assertThat(keyedExecutor.getPendingKeyCount()).isEqualTo(2);
            assertThat(keyedExecutor.getCoalescedCount()).isGreaterThanOrEqualTo(2);

            blocker.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline && !(executed.contains("a2") && executed.contains("b2"))) {
                Thread.sleep(20);
            }
            assertThat(executed).contains("a2", "b2");
            assertThat(executed).doesNotContain("a1", "b1");
        } finally {
            keyedExecutor.shutdown();
        }
    }

    @Test
    @DisplayName("A parked fan-out task records one delivery gap per channel for forced reset")
    void parkedTask_marksOneDeliveryGapPerChannel() throws Exception {
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        delegate.execute(() -> {
            started.countDown();
            await(blocker);
        });
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

        // Observe the channel before any gap so this is a reconnect, not a first-ever cold start.
        assertThat(executor.hasUnresolvedGap("channel-x")).isFalse();

        executor.execute(() -> { }); // fills queue
        executor.execute(() -> { }); // rejected -> parked -> gap recorded

        assertThat(executor.hasUnresolvedGap("channel-x")).isTrue();
        assertThat(executor.hasUnresolvedGap("channel-x")).isFalse();
        // The gap is per channel: an unrelated channel that was never observed still cold-starts once.
        assertThat(executor.hasUnresolvedGap("channel-y")).isFalse();

        blocker.countDown();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}