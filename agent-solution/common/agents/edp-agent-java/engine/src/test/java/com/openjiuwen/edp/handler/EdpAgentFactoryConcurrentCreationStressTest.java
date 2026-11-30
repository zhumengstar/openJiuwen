/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.rail.AgentCallback;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DFX-005 PoC: lock-free concurrent per-task agent creation stress.
 *
 * <p>Reproduces the DFX-002 problem-3 stress shape: 16 threads x 300
 * rounds of concurrent create -&gt; ensureInitialized -&gt; destroy, where
 * every per-task agent reuses the SAME deterministic {@link AgentCard} id
 * as the startup singleton (exactly like {@code EdpAgentFactory}'s
 * per-task agents), so all instances collide on the global
 * CallbackFramework event lists and the shared ResourceMgr entries.
 *
 * <p>Baseline (official agent-core-java 0.1.15, commit 2f5ab88b): the
 * DFX-002 analysis measured ~2.1% failed rounds (all
 * ConcurrentModificationException from CallbackFramework.unregister
 * during destroy). The 930-built core (DFX-005 PR-1: owner-based
 * registration, structureLock, synchronized unregister) must complete
 * 4800/4800 rounds with zero failures, keep the startup singleton
 * intact, and leave the shared event lists drained back to the
 * singleton baseline.
 *
 * <p>Probes for {@code listCallbacks}/{@code isDestroyed} are
 * reflection-based because they only exist from 0.1.16 onwards; on older
 * cores the corresponding assertions degrade to skips instead of compile
 * errors, so the same class runs red and green.
 */
@DisplayName("EdpAgentFactory lock-free concurrent creation stress (DFX-005 PoC)")
@Timeout(300)
class EdpAgentFactoryConcurrentCreationStressTest {
    private static final Logger log = LoggerFactory.getLogger(EdpAgentFactoryConcurrentCreationStressTest.class);

    private static final int THREADS = 16;

    private static final int ROUNDS = 300;

    private static final String CARD_ID = "edp-poc-shared-task-agent";

    /** Rail with one callback per event, mirroring business rails (EdpaTodoRail, EdpaEventRail). */
    static final class StressRail extends AgentRail {
        final AtomicInteger fires = new AtomicInteger();

        @Override
        public Map<AgentCallbackEvent, AgentCallback> getCallbacks() {
            Map<AgentCallbackEvent, AgentCallback> callbacks =
                    new LinkedHashMap<>();
            for (AgentCallbackEvent event : AgentCallbackEvent.values()) {
                callbacks.put(event, ctx -> {
                    fires.incrementAndGet();
                    return CompletableFuture.completedFuture(null);
                });
            }
            return callbacks;
        }
    }

    @Test
    void concurrentCreateInitDestroy_zeroFailuresSingletonIntact() throws Exception {
        DeepAgent singleton = startSingleton();
        Map<String, Integer> baseline = captureBaseline();
        Map<String, AtomicInteger> failuresByType = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<Throwable> samples = new ConcurrentLinkedQueue<>();
        AtomicInteger successes = new AtomicInteger();
        try {
            runStress(failuresByType, samples, successes);
        } finally {
            logStressResult(failuresByType, successes);
        }

        assertZeroFailures(failuresByType, samples);
        assertThat(successes.get())
                .as("successful create->init->destroy rounds")
                .isEqualTo(THREADS * ROUNDS);
        assertThat(singleton.getCard().getId())
                .as("startup singleton must stay usable after the churn")
                .isEqualTo(CARD_ID);
        destroyedProbe(singleton).ifPresent(singletonDestroyed ->
                assertThat(singletonDestroyed)
                        .as("per-task churn must not destroy the startup singleton")
                        .isFalse());
        assertSharedEventsBackToBaseline(baseline);
        singleton.destroy();
    }

    private DeepAgent startSingleton() {
        DeepAgent singleton = HarnessFactory.createDeepAgent(sharedCard(),
                DeepAgentConfig.builder().rails(List.of(new StressRail())).build(), null);
        singleton.ensureInitialized();
        return singleton;
    }

    private void runStress(Map<String, AtomicInteger> failuresByType, ConcurrentLinkedQueue<Throwable> samples,
            AtomicInteger successes) throws InterruptedException {
        ExecutorService pool = new ThreadPoolExecutor(THREADS, THREADS, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(THREADS), runnable -> {
                    Thread thread = new Thread(runnable, "edp-poc-stress");
                    thread.setUncaughtExceptionHandler((failedThread, error) ->
                        log.error("Uncaught exception in {}: {}", failedThread.getName(), error.getMessage()));
                    return thread;
                });
        try {
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(THREADS);
            for (int t = 0; t < THREADS; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < ROUNDS; round++) {
                            createInitDestroyOne(failuresByType, samples, successes);
                        }
                    } catch (InterruptedException e) {
                        // Workers are only interrupted by shutdownNow() after the
                        // done latch times out, i.e. the test is already failing;
                        // ending this worker early cannot change that outcome.
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(240L, TimeUnit.SECONDS))
                    .as("all %d stress threads must finish", THREADS).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Runs one create-init-destroy cycle and tallies the outcome.
     *
     * <p>The {@link FutureTask} captures every throwable thrown by the cycle
     * (including {@link Error}s) and rethrows it wrapped in
     * {@link ExecutionException}, so the failure tally below stays exhaustive
     * without catching the forbidden base types.
     *
     * @param failuresByType failure counters keyed by exception class name
     * @param samples        collects up to three failure samples for the report
     * @param successes      counter incremented on each successful cycle
     * @throws InterruptedException if the worker was interrupted; the worker
     *                              loop then exits without counting this round
     */
    private void createInitDestroyOne(Map<String, AtomicInteger> failuresByType,
            ConcurrentLinkedQueue<Throwable> samples, AtomicInteger successes) throws InterruptedException {
        FutureTask<Void> cycle = new FutureTask<>(() -> {
            DeepAgent agent = HarnessFactory.createDeepAgent(sharedCard(),
                    DeepAgentConfig.builder().rails(List.of(new StressRail())).build(), null);
            agent.ensureInitialized();
            agent.destroy();
            return null;
        });
        cycle.run();
        try {
            cycle.get();
            successes.incrementAndGet();
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            failuresByType.computeIfAbsent(cause.getClass().getName(), key -> new AtomicInteger())
                    .incrementAndGet();
            if (samples.size() < 3) {
                samples.add(cause);
            }
        }
    }

    private void assertZeroFailures(Map<String, AtomicInteger> failuresByType,
            ConcurrentLinkedQueue<Throwable> samples) {
        StringBuilder sampleText = new StringBuilder();
        for (Throwable sample : samples) {
            sampleText.append(sample).append(" @ ")
                    .append(sample.getStackTrace().length > 0 ? sample.getStackTrace()[0] : "?").append("; ");
        }
        assertThat(failuresByType)
                .as("16x300 create->init->destroy rounds must all succeed; failure profile=%s; samples=%s",
                        failuresByType, sampleText)
                .isEmpty();
    }

    private void assertSharedEventsBackToBaseline(Map<String, Integer> baseline) {
        for (Map.Entry<String, Integer> entry : baseline.entrySet()) {
            assertThat(liveCallbacks(entry.getKey()))
                    .as("shared event %s must drain back to the singleton baseline (%d)",
                            entry.getKey(), entry.getValue())
                    .isEqualTo(entry.getValue());
        }
    }

    private Map<String, Integer> captureBaseline() {
        Map<String, Integer> baseline = new LinkedHashMap<>();
        for (AgentCallbackEvent event : AgentCallbackEvent.values()) {
            String eventName = CARD_ID + "_" + event.getValue();
            int live = liveCallbacks(eventName);
            if (live >= 0) {
                baseline.put(eventName, live);
            }
        }
        if (baseline.isEmpty()) {
            log.info("listCallbacks probe unavailable on this core; drain assertions are skipped");
        }
        return baseline;
    }

    private static AgentCard sharedCard() {
        return AgentCard.builder().id(CARD_ID).name(CARD_ID)
                .description("per-task shared card (DFX-005 PoC)").build();
    }

    /**
     * Reflection probe for the live callback count via listCallbacks
     * (agent-core-java 0.1.16+).
     *
     * @param eventName the callback event name to inspect
     * @return the live callback count, or -1 when the probe is unavailable
     */
    private static int liveCallbacks(String eventName) {
        try {
            Object framework = Runner.callbackFramework();
            Method listCallbacks = framework.getClass().getMethod("listCallbacks", String.class);
            List<?> callbacks = (List<?>) listCallbacks.invoke(framework, eventName);
            return callbacks.size();
        } catch (ReflectiveOperationException e) {
            return -1;
        }
    }

    /**
     * Reflection probe for DeepAgent.isDestroyed (agent-core-java 0.1.16+).
     *
     * @param agent the agent to inspect
     * @return the destroyed flag when the probe is available, otherwise empty
     */
    private static Optional<Boolean> destroyedProbe(DeepAgent agent) {
        try {
            Method isDestroyed = DeepAgent.class.getMethod("isDestroyed");
            Object result = isDestroyed.invoke(agent);
            if (result instanceof Boolean destroyed) {
                return Optional.of(destroyed);
            }
            return Optional.empty();
        } catch (ReflectiveOperationException e) {
            return Optional.empty();
        }
    }

    private void logStressResult(Map<String, AtomicInteger> failuresByType, AtomicInteger successes) {
        log.info("DFX-005 PoC stress finished: successes={}, failureProfile={}", successes.get(), failuresByType);
    }
}
