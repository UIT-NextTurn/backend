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

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}