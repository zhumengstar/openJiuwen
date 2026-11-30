/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.handlers;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.agents.harness.team.handlers.WorkflowState.WorkflowProgress;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

class WorkflowMonitorHandlerTest {
    @Test
    void aggregatesTypedWorkflowProgressAndPersistsCheckpoint() {
        AtomicInteger saves = new AtomicInteger();
        WorkflowMonitorHandler handler = new WorkflowMonitorHandler(new QueueSource(), "session-1", "web",
                Map.of(), (sessionId, runs) -> saves.incrementAndGet());

        handler.processEvent(progress("workflow_started", "run-1", null, null));
        handler.processEvent(progress("agent_started", "run-1", "research", "member-1"));
        handler.processEvent(progress("agent_completed", "run-1", "research", "member-1"));
        handler.processEvent(progress("workflow_completed", "run-1", null, null));

        assertThat(saves).hasValue(4);
        assertThat(handler.getWorkflowSnapshot()).singleElement().satisfies(run -> {
            assertThat(run).containsEntry("id", "run-1").containsEntry("status", "completed")
                    .containsEntry("agent_count", 1).containsEntry("completed_agent_count", 1);
        });
    }

    @Test
    void consumesTypedSourceWithoutPollingSleepAndStopsItsLifecycle() {
        QueueSource source = new QueueSource();
        WorkflowMonitorHandler handler = new WorkflowMonitorHandler(source, "session-2", "web", Map.of(),
                WorkflowCheckpointStore.none());

        handler.start();
        source.emit(progress("workflow_started", "run-2", null, null));

        Awaitility.await().atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(handler.getWorkflowSnapshot()).singleElement()
                        .satisfies(run -> assertThat(run).containsEntry("id", "run-2")));
        handler.stop();

        assertThat(source.started).isTrue();
        assertThat(source.stopped).isTrue();
        assertThat(handler.isRunning()).isFalse();
    }

    private static WorkflowProgress progress(String kind, String runId, String phase, String agentId) {
        WorkflowProgress progress = new WorkflowProgress();
        progress.setKind(kind);
        progress.setRunId(runId);
        progress.setWorkflowName("Research workflow");
        progress.setDescription("Gather evidence");
        progress.setPhase(phase);
        progress.setLabel(agentId);
        progress.setAgentId(agentId);
        progress.setNodeType("agent");
        progress.setOutcome("done");
        progress.setText("done");
        return progress;
    }

    private static final class QueueSource implements WorkflowEventSource {
        private static final WorkflowProgress END = new WorkflowProgress();
        private final LinkedBlockingQueue<WorkflowProgress> events = new LinkedBlockingQueue<>();
        private volatile boolean started;
        private volatile boolean stopped;

        @Override
        public void start() {
            started = true;
        }

        @Override
        public void stop() {
            stopped = true;
            events.offer(END);
        }

        @Override
        public Iterable<WorkflowProgress> events() {
            return () -> new Iterator<>() {
                private WorkflowProgress next;

                @Override
                public boolean hasNext() {
                    try {
                        next = events.take();
                        return next != END;
                    } catch (InterruptedException ignored) {
                        return false;
                    }
                }

                @Override
                public WorkflowProgress next() {
                    return next;
                }
            };
        }

        private void emit(WorkflowProgress event) {
            events.offer(event);
        }
    }
}
