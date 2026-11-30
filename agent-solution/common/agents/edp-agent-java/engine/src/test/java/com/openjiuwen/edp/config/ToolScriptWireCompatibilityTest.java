/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verifies the adapter wire shape without exercising a production gateway or UI.
 *
 * @since 2026-09-08
 */
class ToolScriptWireCompatibilityTest {
    private final EdpaCustomRestAdapter adapter = new EdpaCustomRestAdapter(null);
    private final CustomRestProtocolAdapter.Context context = new CustomRestProtocolAdapter.Context(Map.of(),
            Map.of("conversation_id", "conversation"), Map.of(), Map.of("message", "continue"), List.of());

    @Test
    void customStreamKeepsA2aArtifactAndDataPartPayloadUnchanged() {
        Map<String, Object> event = Map.of("event", "tool_end", "tool", "calculator", "content", "result 42",
                "timestamp", 123L, "conversation_id", "conversation", "tool_call_id", "call");
        Map<String, Object> envelope = Map.of("type", "custom", "index", 0, "payload", event);
        Artifact artifact = Artifact.builder().artifactId("artifact").parts(new DataPart(envelope)).build();
        var wire = new TaskArtifactUpdateEvent("task", artifact, "conversation", false, true, Map.of());
        var projected = adapter.fromA2AStreamEvent(wire, context);
        assertEquals("message", projected.event());
        assertSame(wire, projected.data());
        DataPart part = assertInstanceOf(DataPart.class, wire.artifact().parts().get(0));
        assertEquals(envelope, part.data());
    }

    @Test
    void nonstreamErrorAndOriginalResumeInputKeepTheirContract() {
        Task task = Task.builder().id("task").contextId("conversation")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
        Map<?, ?> projected = assertInstanceOf(Map.class, adapter.fromA2ATask(task, context));
        assertEquals(Set.of("task_id", "context_id", "state"), projected.keySet());
        var error = new CustomRestProtocolAdapter.CustomRestError(409, "CONVERSATION_BUSY", "busy");
        assertEquals(Map.of("error", "CONVERSATION_BUSY", "message", "busy"), adapter.fromError(error, context));
        assertEquals("error", adapter.fromStreamError(error, context).event());
        assertEquals("conversation", adapter.toA2ARequest(context).params().message().contextId());
        assertEquals(1, adapter.toA2ARequest(context).params().message().parts().size());
    }

    @Test
    void overloadBusinessCodeSurfacesInErrorAndStreamError() {
        var error = new CustomRestProtocolAdapter.CustomRestError(503, "concurrent_limit_reached",
                "Concurrent task limit reached", "CONCURRENCY_LIMIT_REACHED");

        Map<?, ?> projected = assertInstanceOf(Map.class, adapter.fromError(error, context));
        assertEquals("concurrent_limit_reached", projected.get("error"));
        assertEquals("Concurrent task limit reached", projected.get("message"));
        assertEquals("CONCURRENCY_LIMIT_REACHED", projected.get("businessCode"));

        CustomRestProtocolAdapter.SseEvent sse = adapter.fromStreamError(error, context);
        assertEquals("error", sse.event());
        Map<?, ?> data = assertInstanceOf(Map.class, sse.data());
        assertEquals("CONCURRENCY_LIMIT_REACHED", data.get("businessCode"));
    }
}
