/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.edp.handler.EdpaExtHandler.InitResult;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Concurrency tests for {@link EdpAgentFactory} (DFX-002 §7.4, updated for
 * the DFX-005 lock removal).
 *
 * <p>Verifies that {@code create()} runs concurrently (no factory-level
 * lock), that a failing creation does not poison the factory, and that
 * {@code destroy()} never waits for an in-flight creation.
 *
 * <p>Uses a test subclass that overrides {@code createAgent()} to avoid
 * {@code MockedStatic}, which is thread-local and invisible to worker threads.
 *
 * @since 0.1.2
 */
class EdpAgentFactoryConcurrencyTest {
    private static final Logger log = LoggerFactory.getLogger(EdpAgentFactoryConcurrencyTest.class);

    private static final int THREAD_COUNT = 10;

    private static InitResult createInitResult(AgentCard card, DeepAgentConfig config) {
        DeepAgent mockDeepAgent = mock(DeepAgent.class);
        when(mockDeepAgent.getCard()).thenReturn(card);
        when(mockDeepAgent.getConfig()).thenReturn(config);
        InitResult initResult = new InitResult();
        initResult.setDeepAgent(mockDeepAgent);
        return initResult;
    }

    /**
     * Testable factory that overrides createAgent() to track concurrency
     * without relying on MockedStatic.
     */
    private static class TestableFactory extends EdpAgentFactory {
        final AtomicInteger concurrentCount = new AtomicInteger(0);
        final AtomicInteger maxConcurrent = new AtomicInteger(0);
        final AtomicInteger totalCalls = new AtomicInteger(0);
        volatile long sleepMs = 0L;
        volatile boolean throwOnFirst = false;
        final AtomicInteger callCount = new AtomicInteger(0);

        TestableFactory(InitResult initResult) {
            super(initResult);
        }

        @Override
        protected DeepAgent createAgent() {
            int count = totalCalls.incrementAndGet();
            if (throwOnFirst && callCount.incrementAndGet() == 1) {
                throw new IllegalStateException("Simulated creation failure");
            }

            int current = concurrentCount.incrementAndGet();
            maxConcurrent.updateAndGet(prev -> Math.max(prev, current));
            try {
                if (sleepMs > 0) {
                    Thread.sleep(sleepMs);
                }
            } catch (InterruptedException e) {
                // The sleep only widens the race window; shutdownNow() runs
                // after all workers are done, so an interrupted sleep means
                // the test is already aborting — ending early is harmless.
            } finally {
                concurrentCount.decrementAndGet();
            }
            return mock(DeepAgent.class);
        }
    }

    @Test
    void concurrentCreate_allSucceedWithDistinctInstances() throws Exception {
        AgentCard card = AgentCard.builder().id("concurrent-agent").name("Concurrent Agent").build();
        DeepAgentConfig config = new DeepAgentConfig();
        TestableFactory factory = new TestableFactory(createInitResult(card, config));

        CyclicBarrier barrier = new CyclicBarrier(THREAD_COUNT);
        Set<Integer> identityHashCodes = ConcurrentHashMap.newKeySet();
        CountDownLatch done = new CountDownLatch(THREAD_COUNT);
        AtomicReference<Exception> firstError = new AtomicReference<>();

        ExecutorService exec = new ThreadPoolExecutor(THREAD_COUNT, THREAD_COUNT,
                0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r);
                    t.setUncaughtExceptionHandler((thr, e) -> log.error("Uncaught: {}", e.getMessage()));
                    return t;
                });
        try {
            for (int i = 0; i < THREAD_COUNT; i++) {
                exec.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        Object agent = factory.create();
                        identityHashCodes.add(System.identityHashCode(agent));
                    } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
                        // capture barrier errors from worker thread — test asserts firstError is null
                        firstError.compareAndSet(null, e);
                    } catch (IllegalStateException e) {
                        // capture factory.create() failures from worker thread
                        firstError.compareAndSet(null, e);
                    } finally {
                        done.countDown();
                    }
                });
            }

            assertThat(done.await(30, TimeUnit.SECONDS))
                    .as("all threads should complete within timeout").isTrue();
            assertThat(firstError.get())
                    .as("no thread should encounter an exception").isNull();
            assertThat(identityHashCodes)
                    .as("each thread should receive a distinct agent instance")
                    .hasSize(THREAD_COUNT);
            assertThat(factory.totalCalls.get()).isEqualTo(THREAD_COUNT);
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void concurrentCreate_runsConcurrently() throws Exception {
        AgentCard card = AgentCard.builder().id("concurrent-agent-2").name("Concurrent Agent 2").build();
        DeepAgentConfig config = new DeepAgentConfig();
        TestableFactory factory = new TestableFactory(createInitResult(card, config));
        factory.sleepMs = 20; // widen the overlap window

        CyclicBarrier barrier = new CyclicBarrier(THREAD_COUNT);
        CountDownLatch done = new CountDownLatch(THREAD_COUNT);

        ExecutorService exec = new ThreadPoolExecutor(THREAD_COUNT, THREAD_COUNT,
                0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r);
                    t.setUncaughtExceptionHandler((thr, e) -> log.error("Uncaught: {}", e.getMessage()));
                    return t;
                });
        try {
            for (int i = 0; i < THREAD_COUNT; i++) {
                exec.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        factory.create();
                    } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
                        // expected barrier interruption in concurrent test scenarios
                    } catch (IllegalStateException e) {
                        // expected factory failure in concurrent test scenarios
                    } finally {
                        done.countDown();
                    }
                });
            }

            assertThat(done.await(60, TimeUnit.SECONDS))
                    .as("all threads should complete within timeout").isTrue();
            assertThat(factory.maxConcurrent.get())
                    .as("lock removal must let createAgent() run in parallel (max concurrent=%d)",
                            factory.maxConcurrent.get())
                    .isGreaterThan(1);
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void createFailure_doesNotPoisonFactory() {
        AgentCard card = AgentCard.builder().id("error-agent").name("Error Agent").build();
        DeepAgentConfig config = new DeepAgentConfig();
        TestableFactory factory = new TestableFactory(createInitResult(card, config));
        factory.throwOnFirst = true;

        // First call throws — the failure must not poison the factory
        try {
            factory.create();
        } catch (IllegalStateException expected) {
            // expected — a failing creation surfaces to exactly one caller
        }

        // Second call must succeed — the factory keeps working after a failure
        Object result = factory.create();
        assertThat(result).isNotNull();
        assertThat(factory.callCount.get()).isEqualTo(2);
    }

    @Test
    void concurrentCreate_destroyDoesNotWaitForInFlightCreate() throws Exception {
        AgentCard card = AgentCard.builder().id("destroy-concurrent").name("Destroy Concurrent").build();
        DeepAgentConfig config = new DeepAgentConfig();

        DeepAgent mockAgent = mock(DeepAgent.class);

        // Start create() in background — it stays in-flight for ~100ms
        CountDownLatch createStarted = new CountDownLatch(1);
        TestableFactory factory = new TestableFactory(createInitResult(card, config)) {
            @Override
            protected DeepAgent createAgent() {
                createStarted.countDown();
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    // Same as above: the sleep only keeps the creation in-flight;
                    // ending it early cannot affect the destroy() timing check.
                }
                return mock(DeepAgent.class);
            }
        };

        ExecutorService exec = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            exec.submit(() -> factory.create());

            // Wait for create() to be in-flight
            createStarted.await(5, TimeUnit.SECONDS);

            // destroy() should NOT block — it never waits for an in-flight creation
            long start = System.nanoTime();
            factory.destroy(mockAgent);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            // destroy() completed quickly while create() was still in-flight
            assertThat(elapsed)
                    .as("destroy() should complete without waiting for an in-flight creation (elapsed=%d ms)", elapsed)
                    .isLessThan(80);
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
