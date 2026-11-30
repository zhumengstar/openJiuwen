/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.bus.consumer.model.AgentBusEventEnvelope;
import com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * RequestHandlerBusA2aBridge 的入口标识绑定测试（issue !203）：bus 信封 traceId 经
 * TrajectoryIdentityBridge 写入统一 carrier（唯一源）、首跳注入 contextId、续跑经
 * TaskStore 查回真实 contextId、非 message 事件不绑定。
 */
class RequestHandlerBusA2aBridgeIdentityTest {
    private final RequestHandler handler = mock(RequestHandler.class);
    private final TaskStore taskStore = mock(TaskStore.class);
    private final AtomicReference<TrajectoryIdentityBridge.IngressIdentity> bound = new AtomicReference<>();

    @AfterEach
    void clearBridge() {
        TrajectoryIdentityBridge.clear();
    }

    @Test
    void firstHopInjectsContextIdAndBindsEnvelopeTrace() throws Exception {
        RequestHandlerBusA2aBridge bridge = new RequestHandlerBusA2aBridge(() -> handler, () -> taskStore);
        TrajectoryIdentityBridge.register(bound::set);
        Task done = task("t-1", "ctx", TaskState.TASK_STATE_COMPLETED);
        when(handler.onMessageSend(any(), any())).thenReturn(done);
        bridge.handle(envelope("trace-bus-1"), payload("{\"jsonrpc\":\"2.0\",\"id\":\"1\","
                + "\"method\":\"SendMessage\",\"params\":{\"message\":{\"role\":\"ROLE_USER\","
                + "\"parts\":[{\"kind\":\"text\",\"text\":\"hi\"}],\"messageId\":\"m1\",\"kind\":\"message\"}}}"));
        ArgumentCaptor<MessageSendParams> captor = ArgumentCaptor.forClass(MessageSendParams.class);
        org.mockito.Mockito.verify(handler).onMessageSend(captor.capture(), any(ServerCallContext.class));
        String injected = captor.getValue().message().contextId();
        assertThat(injected).isNotBlank();
        assertThat(bound.get().contextId()).isEqualTo(injected);
        assertThat(bound.get().traceId()).isEqualTo("trace-bus-1");
        assertThat(bound.get().tenantId()).isEqualTo("tenant-1");
        assertThat(bound.get().channel()).isEqualTo("bus");
    }

    @Test
    void continuationWithContextIdBindsAsIs() throws Exception {
        RequestHandlerBusA2aBridge bridge = new RequestHandlerBusA2aBridge(() -> handler, () -> taskStore);
        TrajectoryIdentityBridge.register(bound::set);
        when(handler.onMessageSend(any(), any())).thenReturn(task("t-2", "conv-9", TaskState.TASK_STATE_COMPLETED));
        bridge.handle(envelope("trace-bus-2"), payload("{\"jsonrpc\":\"2.0\",\"id\":\"2\","
                + "\"method\":\"SendMessage\",\"params\":{\"message\":{\"role\":\"ROLE_USER\","
                + "\"contextId\":\"conv-9\",\"taskId\":\"t-2\","
                + "\"parts\":[{\"kind\":\"text\",\"text\":\"hi\"}],\"messageId\":\"m2\",\"kind\":\"message\"}}}"));
        assertThat(bound.get().contextId()).isEqualTo("conv-9");
        assertThat(bound.get().traceId()).isEqualTo("trace-bus-2");
    }

    @Test
    void continuationWithOnlyTaskIdResolvesContextIdViaTaskStore() throws Exception {
        RequestHandlerBusA2aBridge bridge = new RequestHandlerBusA2aBridge(() -> handler, () -> taskStore);
        TrajectoryIdentityBridge.register(bound::set);
        when(taskStore.get("t-3")).thenReturn(task("t-3", "conv-real", TaskState.TASK_STATE_WORKING));
        when(handler.onMessageSend(any(), any())).thenReturn(task("t-3", "conv-real", TaskState.TASK_STATE_COMPLETED));
        bridge.handle(envelope("trace-bus-3"), payload("{\"jsonrpc\":\"2.0\",\"id\":\"3\","
                + "\"method\":\"SendMessage\",\"params\":{\"message\":{\"role\":\"ROLE_USER\","
                + "\"taskId\":\"t-3\","
                + "\"parts\":[{\"kind\":\"text\",\"text\":\"hi\"}],\"messageId\":\"m3\",\"kind\":\"message\"}}}"));
        assertThat(bound.get().contextId()).isEqualTo("conv-real");
    }

    @Test
    void invalidContinuationTaskIsRejectedBeforeBinding() {
        RequestHandlerBusA2aBridge bridge = new RequestHandlerBusA2aBridge(() -> handler, () -> taskStore);
        TrajectoryIdentityBridge.register(bound::set);
        org.mockito.Mockito.doThrow(new org.a2aproject.sdk.spec.A2AError(-32002, "task not found", null))
                .when(handler).validateRequestedTask("bad-task");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bridge.handle(envelope("trace-bus-x"),
                payload("{\"jsonrpc\":\"2.0\",\"id\":\"5\","
                        + "\"method\":\"SendMessage\",\"params\":{\"message\":{\"role\":\"ROLE_USER\","
                        + "\"taskId\":\"bad-task\","
                        + "\"parts\":[{\"kind\":\"text\",\"text\":\"hi\"}],\"messageId\":\"m5\","
                        + "\"kind\":\"message\"}}}")))
                .isInstanceOf(RequestHandlerBusA2aBridge.A2ARequestFailure.class);
        assertThat(bound.get()).isNull();
    }

    @Test
    void queryEventsAreNotBound() throws Exception {
        RequestHandlerBusA2aBridge bridge = new RequestHandlerBusA2aBridge(() -> handler, () -> taskStore);
        TrajectoryIdentityBridge.register(bound::set);
        when(handler.onGetTask(any(), any())).thenReturn(task("t-4", "conv-4", TaskState.TASK_STATE_COMPLETED));
        bridge.handle(envelopeOf("A2A_CALL_QUERY_REQUESTED", "trace-bus-4"), payload("{\"jsonrpc\":\"2.0\","
                + "\"id\":\"4\",\"method\":\"GetTask\",\"params\":{\"id\":\"t-4\"}}"));
        assertThat(bound.get()).isNull();
    }

    private static AgentBusEventEnvelope envelope(String traceId) {
        return envelopeOf("A2A_CALL_REQUESTED", traceId);
    }

    private static AgentBusEventEnvelope envelopeOf(String eventType, String traceId) {
        return new AgentBusEventEnvelope(eventType, "m", "tenant-1", "src", "tgt", null, "corr-1", traceId,
                "idem-1", Instant.now().plusSeconds(60), null, null);
    }

    private static byte[] payload(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static Task task(String id, String contextId, TaskState state) {
        return Task.builder().id(id).contextId(contextId).status(new TaskStatus(state)).build();
    }
}
