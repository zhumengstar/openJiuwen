/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A DeepAgent invocation keeps its directory and Agent usage until the last business iteration
 * finished, even when the outer loop ends on a completion timeout.
 *
 * @since 2026-10-23
 */
class SkillDeepAgentExecutionTest {
    @TempDir
    Path temporary;

    @Test
    void streamWaitsThroughFinalBusinessTaskIterationAfterOuterTimeout() throws Exception {
        verifyTimeoutLifetime(true, false);
    }

    @Test
    void syncInvokeWaitsForFinalTaskIterationAfterTimeout() throws Exception {
        verifyTimeoutLifetime(false, false);
    }

    @Test
    void dispatchRetainsBeforeInnerBeforeInvokeCanStart() throws Exception {
        verifyTimeoutLifetime(true, true);
    }

    private void verifyTimeoutLifetime(boolean streaming, boolean delayBeforeCoreHooks) throws Exception {
        var latches = new TimeoutLatches(
                new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1),
                new CountDownLatch(1), new CountDownLatch(1));
        String id = UUID.randomUUID().toString();
        DeepAgent deep = timeoutAgent(id, latches, delayBeforeCoreHooks);
        registerTimeoutRails(deep, latches, delayBeforeCoreHooks);
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var usage = testGuard(coordinator).begin(deep.getAgent());
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            var request = new ExecutionRequest(deep, Map.of("query", "read", "conversation_id", id), id, usage);
            Future<?> completion = startCompletion(request, streaming, executor);
            assertUsageSurvivesOuterTimeout(latches, completion, delayBeforeCoreHooks, coordinator, usage);
            releaseAndAwaitTail(latches, completion, coordinator);
            completion.get(5, TimeUnit.SECONDS);
            closePublication(coordinator);
        } finally {
            latches.releaseWorker().countDown();
            latches.releaseTail().countDown();
            usage.close();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            deep.destroy();
        }
    }

    private DeepAgent timeoutAgent(String id, TimeoutLatches latches, boolean delayBeforeCoreHooks) {
        AgentCard card = AgentCard.builder().id(id).name(id).build();
        var deep = new DeepAgent(
                card,
                DeepAgentConfig.builder().workspacePath(temporary.toString()).enableTaskLoop(true)
                .completionTimeout(1.0).maxIterations(1).build(), null);
        if (delayBeforeCoreHooks) {
            deep.setReactAgent(delayedWorker(card, latches), false);
        }
        return deep;
    }

    private static ReActAgent delayedWorker(AgentCard card, TimeoutLatches latches) {
        return new ReActAgent(card) {
            @Override
            public Object invoke(Object inputs, AgentSessionApi session, Map<String, Object> kwargs) {
                latches.workerEntered().countDown();
                awaitUninterruptibly(latches.releaseWorker());
                return super.invoke(inputs, session, kwargs);
            }
        };
    }

    private static void registerTimeoutRails(DeepAgent deep, TimeoutLatches latches, boolean delayBeforeCoreHooks) {
        deep.getAgent().registerRail(new AgentRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext context) {
                latches.hookEntered().countDown();
                if (!delayBeforeCoreHooks) {
                    latches.workerEntered().countDown();
                    awaitUninterruptibly(latches.releaseWorker());
                }
                context.requestForceFinish(Map.of("output", "finished", "result_type", "answer"));
            }
        }).toCompletableFuture().join();
        deep.registerRail(new DeepAgentRail() {
            @Override
            public void afterTaskIteration(CallbackContext context) {
                latches.tailEntered().countDown();
                awaitUninterruptibly(latches.releaseTail());
            }
        }).join();
    }

    private static SkillInvocationGuard testGuard(SkillPublicationCoordinator coordinator) {
        return new SkillInvocationGuard(timeout -> {
            try {
                return coordinator.acquireUsage(timeout);
            } catch (InterruptedException | TimeoutException failure) {
                throw new IllegalStateException(failure);
            }
        }, Duration.ofSeconds(5));
    }

    private static Future<?> startCompletion(
            ExecutionRequest request, boolean streaming, ThreadPoolExecutor executor) {
        if (streaming) {
            var stream = SkillStreamExecution.run(
                    request.agent(), request.inputs(), request.id(), List.of(StreamMode.OUTPUT),
                    request.usage().context());
            return executor.submit(() -> {
                while (stream.hasNext()) {
                    stream.next();
                }
            });
        }
        return executor.submit(() -> SkillStreamExecution.invoke(
                request.agent(), request.inputs(), request.id(), request.usage().context()));
    }

    private static void assertUsageSurvivesOuterTimeout(
            TimeoutLatches latches, Future<?> completion, boolean delayBeforeCoreHooks,
            SkillPublicationCoordinator coordinator, SkillInvocationGuard.InvocationUsage usage)
            throws InterruptedException {
        assertThat(latches.workerEntered().await(5, TimeUnit.SECONDS)).isTrue();
        usage.close();
        assertThat(coordinator.awaitPublication(Duration.ofMillis(1300))).isEmpty();
        assertThat(completion.isDone()).isFalse();
        if (delayBeforeCoreHooks) {
            assertThat(latches.hookEntered().getCount()).isEqualTo(1);
        }
    }

    private static void releaseAndAwaitTail(
            TimeoutLatches latches, Future<?> completion, SkillPublicationCoordinator coordinator)
            throws InterruptedException {
        latches.releaseWorker().countDown();
        assertThat(latches.tailEntered().await(5, TimeUnit.SECONDS)).isTrue();
        // Business DeepAgent callbacks still block publication and completion after the outer timeout.
        assertThat(coordinator.awaitPublication(Duration.ofMillis(150))).isEmpty();
        assertThat(completion.isDone()).isFalse();
        latches.releaseTail().countDown();
    }

    private static void closePublication(SkillPublicationCoordinator coordinator) throws InterruptedException {
        var publication = coordinator.awaitPublication(Duration.ofSeconds(2));
        assertThat(publication).isPresent();
        publication.orElseThrow().close();
    }

    private record TimeoutLatches(
            CountDownLatch workerEntered, CountDownLatch releaseWorker, CountDownLatch hookEntered,
            CountDownLatch tailEntered, CountDownLatch releaseTail) {
    }

    private record ExecutionRequest(
            DeepAgent agent, Map<String, Object> inputs, String id, SkillInvocationGuard.InvocationUsage usage) {
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        while (latch.getCount() != 0) {
            try {
                latch.await();
            } catch (InterruptedException cancellation) {
                // This fixture intentionally models an operation that cannot stop early.
            }
        }
    }
}
