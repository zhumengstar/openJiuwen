/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Stream usage lifetime: cancellation waits for an uninterruptible producer, frame timeouts cannot
 * release it early, and the final frame closes it exactly once.
 *
 * @since 2026-10-23
 */
class SkillStreamExecutionTest {
    @TempDir
    Path temporary;

    @Test
    void cancellationWaitsForUninterruptibleProducer() throws Exception {
        verifyCancelledProducer(false);
    }

    @Test
    void interruptionAndFrameTimeoutsKeepProducerUsage() throws Exception {
        verifyCancelledProducer(true);
    }

    @Test
    void consumerFrameTimeoutCannotRunPostRunEarly() throws Exception {
        verifyCancelledProducer(true, true);
    }

    @Test
    void outerCompletionTimeoutKeepsRunningInnerWorker() throws Exception {
        var latches = new StreamLatches(new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));
        String id = UUID.randomUUID().toString();
        var agent = blockingTaskLoopAgent(id, latches);
        var coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var usage = testGuard(coordinator).begin(agent.getAgent());
        var stream = SkillStreamExecution.run(
                agent, Map.of("query", "run", "conversation_id", id), id, List.of(StreamMode.OUTPUT),
                usage.context());
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            assertThat(latches.entered().await(5, TimeUnit.SECONDS)).isTrue();
            usage.close();
            var consuming = executor.submit(() -> {
                while (stream.hasNext()) {
                    stream.next();
                }
                return true;
            });
            // Core emits its outer END after one second. Skill usage must wait for the actual worker.
            assertThat(coordinator.awaitPublication(Duration.ofMillis(1300))).isEmpty();
            assertThat(latches.finished().getCount()).isEqualTo(1);
            assertThat(consuming.isDone()).isFalse();
            latches.release().countDown();
            assertThat(latches.finished().await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(consuming.get(5, TimeUnit.SECONDS)).isTrue();
            closePublication(coordinator);
        } finally {
            latches.release().countDown();
            usage.close();
            assertThat(latches.finished().await(5, TimeUnit.SECONDS)).isTrue();
            executor.shutdownNow();
            agent.destroy();
        }
    }

    @Test
    void deepAgentCancellationAlsoWaitsForTheActualTaskLoop() throws Exception {
        var latches = new StreamLatches(new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));
        String id = UUID.randomUUID().toString();
        var agent = blockingDeepRailAgent(id, latches);
        var coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var usage = testGuard(coordinator).begin(agent.getAgent());
        var stream = SkillStreamExecution.run(
                agent, Map.of("query", "run", "conversation_id", id), id, List.of(StreamMode.OUTPUT),
                usage.context());
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            assertThat(latches.entered().await(5, TimeUnit.SECONDS)).isTrue();
            usage.close();
            var closing = executor.submit(() -> {
                if (stream instanceof AutoCloseable closeable) {
                    closeable.close();
                }
                return true;
            });
            assertThat(coordinator.awaitPublication(Duration.ofMillis(150))).isEmpty();
            assertThat(closing.isDone()).isFalse();
            latches.release().countDown();
            assertThat(closing.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(latches.finished().await(1, TimeUnit.SECONDS)).isTrue();
            closePublication(coordinator);
        } finally {
            latches.release().countDown();
            usage.close();
            executor.shutdownNow();
            agent.destroy();
        }
    }

    private void verifyCancelledProducer(boolean shortFrameTimeout) throws Exception {
        verifyCancelledProducer(shortFrameTimeout, false);
    }

    private void verifyCancelledProducer(boolean shortFrameTimeout, boolean timeoutFromHasNext) throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var closeEntered = new CountDownLatch(1);
        var agent = uninterruptibleProducer(entered, interrupted, release, finished);
        AgentSession session = sessionFor(agent, shortFrameTimeout);
        var coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var usage = testGuard(coordinator).begin(agent);
        var stream = SkillStreamExecution.run(agent, Map.of("query", "run"), session, List.of(StreamMode.OUTPUT),
                usage.context());
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            usage.close();
            // The stream owns an explicit inherited reference independently of caller thread.
            var closing = executor.submit(() -> closeOrAwaitFirstFrame(stream, timeoutFromHasNext, closeEntered));
            boolean interruptClosingThread = shortFrameTimeout && !timeoutFromHasNext;
            if (interruptClosingThread) {
                assertThat(closeEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(closing.cancel(true)).isTrue();
            }
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.awaitPublication(Duration.ofMillis(150))).isEmpty();
            if (interruptClosingThread) {
                assertThat(closing.isCancelled()).isTrue();
            } else {
                assertThat(closing.isDone()).isFalse();
            }
            assertThat(finished.getCount()).isEqualTo(1);
            release.countDown();
            if (!interruptClosingThread) {
                assertThat(closing.get(5, TimeUnit.SECONDS)).isEqualTo(!timeoutFromHasNext);
            }
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            closePublication(coordinator);
            if (stream instanceof AutoCloseable closeable) {
                closeable.close();
            }
        } finally {
            release.countDown();
            usage.close();
            executor.shutdownNow();
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static ReActAgent uninterruptibleProducer(
            CountDownLatch entered, CountDownLatch interrupted, CountDownLatch release, CountDownLatch finished) {
        String id = UUID.randomUUID().toString();
        return new ReActAgent(AgentCard.builder().id(id).name(id).build()) {
            @Override
            public Object invoke(Object inputs, AgentSessionApi session, Map<String, Object> kwargs) {
                entered.countDown();
                try {
                    // Models a resource-reading tool that cannot stop at Future.cancel(true).
                    while (release.getCount() != 0) {
                        try {
                            release.await();
                        } catch (InterruptedException cancellation) {
                            interrupted.countDown();
                        }
                    }
                    session.writeStream(new OutputSchema("answer", 0, Map.of("output", "finished")));
                    return Map.of("output", "finished", "result_type", "answer");
                } finally {
                    finished.countDown();
                }
            }
        };
    }

    private static AgentSession sessionFor(ReActAgent agent, boolean shortFrameTimeout) {
        String id = agent.getCard().getId();
        if (!shortFrameTimeout) {
            return new AgentSession(id, Map.of(), agent.getCard());
        }
        return new AgentSession(id, Map.of(), agent.getCard()) {
            @Override
            public Iterator<Object> streamIterator() {
                return getInner().streamWriterManager().streamIterator(20, 20, true);
            }
        };
    }

    private static boolean closeOrAwaitFirstFrame(
            Iterator<Object> stream, boolean timeoutFromHasNext, CountDownLatch closeEntered) throws Exception {
        if (timeoutFromHasNext) {
            try {
                stream.hasNext();
            } catch (BaseError timeout) {
                assertThat(timeout.getCode())
                        .isEqualTo(StatusCode.STREAM_OUTPUT_FIRST_CHUNK_INTERVAL_TIMEOUT.getCode());
                return false;
            }
            throw new AssertionError("The test stream must time out before its producer completes");
        }
        closeEntered.countDown();
        if (stream instanceof AutoCloseable closeable) {
            closeable.close();
        }
        return true;
    }

    private DeepAgent blockingTaskLoopAgent(String id, StreamLatches latches) {
        var agent = new DeepAgent(
                AgentCard.builder().id(id).name(id).build(),
                DeepAgentConfig.builder().workspacePath(temporary.toString()).enableTaskLoop(true)
                .completionTimeout(1.0).maxIterations(1).build(), null);
        agent.getAgent().registerRail(new AgentRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext context) {
                latches.entered().countDown();
                awaitUninterruptibly(latches.release());
                context.requestForceFinish(Map.of("output", "read completed", "result_type", "answer"));
            }

            @Override
            public void afterInvoke(AgentCallbackContext context) {
                latches.finished().countDown();
            }
        }).toCompletableFuture().join();
        return agent;
    }

    private DeepAgent blockingDeepRailAgent(String id, StreamLatches latches) {
        var agent = new DeepAgent(
                AgentCard.builder().id(id).name(id).build(),
                DeepAgentConfig.builder().workspacePath(temporary.toString()).enableTaskLoop(true).maxIterations(1)
                .build(), null);
        agent.registerRail(new DeepAgentRail() {
            @Override
            public void beforeInvoke(CallbackContext context) {
                latches.entered().countDown();
                awaitUninterruptibly(latches.release());
                context.reject("Resource operation completed; this fixture does not require a model");
            }

            @Override
            public void afterInvoke(CallbackContext context) {
                latches.finished().countDown();
            }
        }).join();
        return agent;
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

    private static void awaitUninterruptibly(CountDownLatch latch) {
        while (latch.getCount() != 0) {
            try {
                latch.await();
            } catch (InterruptedException ignored) {
                /* represents a resource operation that cannot stop early */
            }
        }
    }

    private static void closePublication(SkillPublicationCoordinator coordinator) throws InterruptedException {
        var publication = coordinator.awaitPublication(Duration.ofSeconds(1));
        assertThat(publication).isPresent();
        publication.orElseThrow().close();
    }

    private record StreamLatches(CountDownLatch entered, CountDownLatch release, CountDownLatch finished) {
    }
}
