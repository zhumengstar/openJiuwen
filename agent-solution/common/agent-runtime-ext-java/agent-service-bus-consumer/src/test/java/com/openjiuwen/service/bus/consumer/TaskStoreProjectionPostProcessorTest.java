/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.bus.consumer.a2a.A2aJsonRpcResponseSerializer;
import com.openjiuwen.service.bus.consumer.a2a.ProjectingTaskStore;
import com.openjiuwen.service.bus.consumer.a2a.TaskStoreProjectionPostProcessor;
import com.openjiuwen.service.bus.consumer.model.Admission;
import com.openjiuwen.service.bus.consumer.model.BusResponseProjection;
import com.openjiuwen.service.bus.consumer.projection.AgentBusProjectionJsonCodec;
import com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore;
import com.openjiuwen.service.bus.consumer.store.InMemoryBusTaskAdmissionStore;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tests TaskStore decoration and durable Task-state projection behavior.
 *
 * @since 2026-07-22
 */
class TaskStoreProjectionPostProcessorTest {
    @Test
    void associatesTaskProjectionWithTheMostRecentContinuationRequest() {
        var admissions = new InMemoryBusTaskAdmissionStore();
        admissions.reserve(new Admission("tenant-a", "idem-1", "digest-1", "task-1", "CLIENT", "corr-1",
                "trace-1", "caller", "runtime", null, "request-1", Admission.State.RESERVED));
        admissions.markAdmitted("tenant-a", "idem-1", "task-1");
        admissions.reserve(new Admission("tenant-a", "idem-2", "digest-2", "task-1", "CLIENT", "corr-2",
                "trace-2", "caller", "runtime", null, "request-2", Admission.State.RESERVED));
        admissions.markAdmitted("tenant-a", "idem-2", "task-1");

        assertThat(admissions.findByTaskId("tenant-a", "task-1")).get()
                .extracting(Admission::requestId, Admission::correlationId)
                .containsExactly("request-2", "corr-2");
    }

    @Test
    void projectsTaskStatesWithPersistentRevision() {
        var admissions = new InMemoryBusTaskAdmissionStore();
        admissions.reserve(new Admission("tenant-a", "idem", "digest", "task-1", "CLIENT", "corr", "trace", "caller",
                "runtime", null, "request-1", Admission.State.RESERVED));
        admissions.markAdmitted("tenant-a", "idem", "task-1");
        List<BusResponseProjection> seen = new ArrayList<>();
        var projectionStore = new InMemoryBusResponseProjectionStore();
        var coordinator = new BusTaskProjectionCoordinator(projectionStore, seen::add);
        coordinator.project(new BusResponseProjection("accepted", "INVOCATION_ACCEPTED", "tenant-a", "corr", "task-1",
                Instant.now(), Map.of(), null, null, null, null, null, "message", "ACCEPTED", 0));
        seen.clear();
        var processor = new TaskStoreProjectionPostProcessor(coordinator, admissions);
        Object processed = processor.postProcessAfterInitialization(new InMemoryTaskStore(), "taskStore");
        assertThat(processed).isInstanceOf(ProjectingTaskStore.class);
        if (!(processed instanceof TaskStore store)) {
            throw new AssertionError("TaskStore post processor returned an incompatible type");
        }

        store.save(task(TaskState.TASK_STATE_INPUT_REQUIRED, "2026-07-20T00:00:01Z"), false);
        assertThat(seen).isEmpty();
        processor.projectCurrent("tenant-a", "task-1");
        assertThat(seen).singleElement().satisfies(p -> {
            assertThat(p.eventType()).isEqualTo("INVOCATION_INPUT_REQUIRED");
            assertThat(p.revision()).isEqualTo(OffsetDateTime.parse("2026-07-20T00:00:01Z").toInstant().toEpochMilli());
            assertThat(p.data().get("a2aResponse")).asString()
                    .contains("\"jsonrpc\":\"2.0\"")
                    .contains("\"id\":\"request-1\"")
                    .contains("\"task\":")
                    .contains("\"id\":\"task-1\"");
        });

        store.save(task(TaskState.TASK_STATE_COMPLETED, "2026-07-20T00:00:02Z"), false);
        assertThat(seen).hasSize(2);
        assertThat(seen.get(1).eventType()).isEqualTo("INVOCATION_TERMINAL");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLIENT", "A2A"})
    void terminalFactsExcludeLargeBusinessOutput(String family) throws Exception {
        var admissions = new InMemoryBusTaskAdmissionStore();
        admissions.reserve(new Admission("tenant-a", "idem", "digest", "task-1", family, "corr", "trace", "caller",
                "runtime", null, "request-1", Admission.State.RESERVED));
        admissions.markAdmitted("tenant-a", "idem", "task-1");
        List<BusResponseProjection> seen = new ArrayList<>();
        var coordinator = new BusTaskProjectionCoordinator(new InMemoryBusResponseProjectionStore(), seen::add);
        var processor = new TaskStoreProjectionPostProcessor(coordinator, admissions);
        String prefix = "A2A".equals(family) ? "A2A_CALL_" : "INVOCATION_";
        coordinator.project(new BusResponseProjection("accepted", prefix + "ACCEPTED", "tenant-a", "corr", "task-1",
                Instant.now(), Map.of("idempotencyResult", "CREATED"), null, null, null, null, null,
                "message", "ACCEPTED", 0));
        seen.clear();
        TaskStore original = new InMemoryTaskStore();
        processor.postProcessAfterInitialization(original, "taskStore");
        String output = "业务输出".repeat(30_000);
        Message message = Message.builder().messageId("message-1").role(Message.Role.ROLE_AGENT)
                .parts(new TextPart(output)).build();
        Task complete = Task.builder().id("task-1").contextId("ctx")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED, message,
                        OffsetDateTime.parse("2026-09-17T00:00:00Z")))
                .artifacts(List.of(Artifact.builder().artifactId("artifact-1").parts(new TextPart(output)).build()))
                .history(List.of(message)).metadata(Map.of("business", output)).build();
        original.save(complete, false);
        processor.projectCurrent("tenant-a", "task-1");

        assertThat(seen).singleElement().satisfies(projection -> {
            String json = new AgentBusProjectionJsonCodec().encode(projection);
            assertThat(json).hasSizeLessThan(1_024).doesNotContain("artifacts", "history", "metadata", "业务输出");
            var decoded = new AgentBusProjectionJsonCodec().decode(json, projection.eventType());
            assertThat(decoded.task().id()).isEqualTo("task-1");
            assertThat(decoded.task().contextId()).isEqualTo("ctx");
            assertThat(decoded.task().status().message()).isNull();
            assertThat(decoded.task().status().timestamp()).isEqualTo(complete.status().timestamp());
            assertThat(decoded.status()).isEqualTo("completed");
            assertThat(decoded.responseId().asText()).isEqualTo("request-1");
            assertThat(projection.eventType()).isEqualTo("A2A".equals(family)
                    ? "A2A_CALL_TERMINAL" : "INVOCATION_TERMINAL");
        });
        assertThat(original.get("task-1")).isEqualTo(complete);
        assertThat(A2aJsonRpcResponseSerializer.queryResult("query-1", original.get("task-1")))
                .contains(output);
    }

    private static Task task(TaskState state, String timestamp) {
        return Task.builder().id("task-1").contextId("ctx")
                .status(new TaskStatus(state, null, OffsetDateTime.parse(timestamp))).build();
    }
}
