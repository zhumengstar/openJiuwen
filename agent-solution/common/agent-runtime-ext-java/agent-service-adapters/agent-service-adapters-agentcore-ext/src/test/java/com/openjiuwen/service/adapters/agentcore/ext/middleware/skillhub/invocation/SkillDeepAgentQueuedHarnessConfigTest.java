/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Harness configurations queued while an invocation holds the gate are applied in order and are not
 * lost when the stream is consumed on another thread.
 *
 * @since 2026-10-23
 */
public class SkillDeepAgentQueuedHarnessConfigTest {
    private static final Map<String, Tail> TAILS = new ConcurrentHashMap<>();

    @TempDir
    Path temporary;

    @Test
    void queuedHarnessBusinessCallbackRemainsProtectedAfterOuterTimeout() throws Exception {
        String id = UUID.randomUUID().toString();
        var latches = new QueuedLatches(new CountDownLatch(1), new CountDownLatch(1), new Tail());
        TAILS.put(id, latches.tail());
        DeepAgent deep = queuedTimeoutAgent(id, latches);
        deep.enqueueHarnessConfig(writeQueuedHarnessConfig().toString());
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        coordinator.markReady();
        var usage = testGuard(coordinator).begin(deep.getAgent());
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            var completion = consumeQueuedStream(deep, id, usage, executor);
            assertHarnessConfigDrained(deep, latches);
            usage.close();
            assertPublicationBlocked(coordinator, Duration.ofMillis(1300));
            assertThat(completion.isDone()).isFalse();
            releaseWorkerAndAwaitTail(latches, coordinator);
            completion.get(5, TimeUnit.SECONDS);
            closePublication(coordinator);
        } finally {
            releaseWorkerAndTail(latches);
            usage.close();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            deep.destroy();
            TAILS.remove(id);
        }
    }

    private DeepAgent queuedTimeoutAgent(String id, QueuedLatches latches) {
        AgentCard card = AgentCard.builder().id(id).name(id).build();
        var deep = new DeepAgent(card, DeepAgentConfig.builder().workspacePath(temporary.toString())
                .enableTaskLoop(true).completionTimeout(1.0).maxIterations(1).build(), null);
        deep.getAgent().registerRail(new AgentRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext context) {
                latches.workerEntered().countDown();
                awaitUninterruptibly(latches.releaseWorker());
                context.requestForceFinish(Map.of("output", "finished", "result_type", "answer"));
            }
        }).toCompletableFuture().join();
        return deep;
    }

    private Path writeQueuedHarnessConfig() throws IOException {
        Path config = temporary.resolve("queued-rails.yaml");
        Files.writeString(config, """
                schema_version: harness_config.v0.1
                name: queued-rails
                resources:
                  rails:
                    - type: package
                      module: com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation
                      class: SkillDeepAgentQueuedHarnessConfigTest$QueuedBusinessRail
                """);
        return config;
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

    private static Future<?> consumeQueuedStream(
            DeepAgent deep, String id, SkillInvocationGuard.InvocationUsage usage, ThreadPoolExecutor executor) {
        var stream = SkillStreamExecution.run(
                deep, Map.of("query", "read", "conversation_id", id), id, List.of(StreamMode.OUTPUT),
                usage.context());
        return executor.submit(() -> {
            while (stream.hasNext()) {
                stream.next();
            }
        });
    }

    private static void assertHarnessConfigDrained(DeepAgent deep, QueuedLatches latches) throws InterruptedException {
        assertThat(latches.workerEntered().await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(deep.getPendingHarnessConfigs()).isEmpty();
        assertThat(deep.findRailsByType(QueuedBusinessRail.class)).hasSize(1);
    }

    private static void releaseWorkerAndAwaitTail(
            QueuedLatches latches, SkillPublicationCoordinator coordinator) throws Exception {
        latches.releaseWorker().countDown();
        assertThat(latches.tail().entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertPublicationBlocked(coordinator, Duration.ofMillis(200));
        latches.tail().release.countDown();
    }

    private static void releaseWorkerAndTail(QueuedLatches latches) {
        latches.releaseWorker().countDown();
        latches.tail().release.countDown();
    }

    private static void closePublication(SkillPublicationCoordinator coordinator) throws InterruptedException {
        var publication = coordinator.awaitPublication(Duration.ofSeconds(2));
        assertThat(publication).isPresent();
        publication.orElseThrow().close();
    }

    private record QueuedLatches(
            CountDownLatch workerEntered, CountDownLatch releaseWorker, Tail tail) {
    }

    /**
     * Business rail whose callback is queued behind the active invocation.
     *
     * @since 2026-10-23
     */
    public static final class QueuedBusinessRail extends DeepAgentRail {
        /**
         * Registers the rail with the priority the harness expects for business configuration
         * callbacks.
         */
        public QueuedBusinessRail() { }

        @Override
        public void afterTaskIteration(CallbackContext context) {
            if (!(context.get("session") instanceof AgentSessionApi session)) {
                throw new IllegalStateException("Missing session in the callback context");
            }
            Tail tail = TAILS.get(session.getSessionId());
            if (tail == null) {
                throw new IllegalStateException("Missing queued business callback fixture");
            }
            tail.entered.countDown();
            awaitUninterruptibly(tail.release);
        }
    }

    private static void assertPublicationBlocked(SkillPublicationCoordinator coordinator, Duration timeout)
            throws Exception {
        var publication = coordinator.awaitPublication(timeout);
        publication.ifPresent(SkillPublicationCoordinator.PublicationPermit::close);
        assertThat(publication).isEmpty();
    }

    private static final class Tail {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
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
