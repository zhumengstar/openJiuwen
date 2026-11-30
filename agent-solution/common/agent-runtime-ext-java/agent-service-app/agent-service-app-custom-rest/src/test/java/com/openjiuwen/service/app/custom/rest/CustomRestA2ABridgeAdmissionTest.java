/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unit tests for admission in {@link CustomRestA2ABridge}. With a
 * {@link TaskAdmissionService} bean the bridge runs the front authoritative
 * admission (pre-acquire and handover, compensating release on synchronous
 * failure before adoption); without it the bridge falls back to the legacy
 * read-only pre-check and never acquires or releases a permit —
 * authoritative admission then happens in
 * {@code A2AAgentExecutor.executeRequest()}.
 *
 * @since 0.1.2
 */
class CustomRestA2ABridgeAdmissionTest {
    @Test
    void prepare_rejectedWith503_whenLimitReached() {
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(1);
        when(gate.currentCount()).thenReturn(1);
        CustomRestA2ABridge bridge = newBridge(mock(RequestHandler.class), gate);

        assertThatThrownBy(() -> bridge.prepare(context(), true))
                .isInstanceOfSatisfying(CustomRestFailure.class,
                        f -> assertThat(f.getHttpStatus()).isEqualTo(503));
        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void prepare_underLimit_executesWithoutGateRelease() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenAnswer(invocation -> completedTask());
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(5);
        CustomRestA2ABridge bridge = newBridge(handler, gate);

        Object result = bridge.executeBlocking(bridge.prepare(context(), true));

        assertThat(result).isEqualTo(Map.of("ok", true));
        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void prepare_unlimitedLimit_skipsPreCheck() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenAnswer(invocation -> completedTask());
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(-1);
        // Extreme count proves the pre-check was skipped (not merely passed):
        // a non-skipped check against MAX_VALUE would reject with 503.
        when(gate.currentCount()).thenReturn(Integer.MAX_VALUE);
        CustomRestA2ABridge bridge = newBridge(handler, gate);

        // Execute fully — the request must succeed, not just pass prepare()
        Object result = bridge.executeBlocking(bridge.prepare(context(), true));

        assertThat(result).isEqualTo(Map.of("ok", true));
        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void prepare_failure_noGateRelease() {
        RequestHandler handler = mock(RequestHandler.class);
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(5);
        CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
        TaskStore store = mock(TaskStore.class);
        when(store.list(any())).thenThrow(new RuntimeException("store unavailable"));
        when(adapter.toA2ARequest(any())).thenReturn(command(false));
        CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);
        ObjectProvider<TaskAdmissionGate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gate);
        bridge.setAdmissionGateProvider(provider);

        assertThatThrownBy(() -> bridge.prepare(context(), true))
                .isInstanceOf(RuntimeException.class);

        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void executeBlocking_a2aError_mappedWithoutGateRelease() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenThrow(new A2AError(-32000, "task not found", null));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(5);
        CustomRestA2ABridge bridge = newBridge(handler, gate);

        assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true)))
                .isInstanceOf(CustomRestFailure.class);

        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void executeBlocking_admissionRejectionFromRuntime_mappedTo503() {
        // A request that slips past the read-only pre-check is rejected by the
        // runtime's authoritative gate; the bridge must surface it with the
        // same 503 shape as its own pre-check instead of INTERNAL's HTTP 500.
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenThrow(
                new A2AError(A2AErrorCodes.INTERNAL.code(),
                        "Service Unavailable: concurrent task limit reached", null));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(5);
        CustomRestA2ABridge bridge = newBridge(handler, gate);

        assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true)))
                .isInstanceOfSatisfying(CustomRestFailure.class, f -> {
                    assertThat(f.getHttpStatus()).isEqualTo(503);
                    assertThat(f.getCode()).isEqualTo("concurrent_limit_reached");
                });

        verify(gate, never()).release();
    }

    @Test
    void streamFailure_admissionRejectionFromRuntime_mappedTo503() {
        RuntimeException wrapped = new RuntimeException("stream failed", new A2AError(
                A2AErrorCodes.INTERNAL.code(), "Service Unavailable: concurrent task limit reached", null));
        CustomRestA2ABridge bridge = newBridge(mock(RequestHandler.class), mock(TaskAdmissionGate.class));

        CustomRestFailure failure = bridge.streamFailure(wrapped);

        assertThat(failure.getHttpStatus()).isEqualTo(503);
        assertThat(failure.getCode()).isEqualTo("concurrent_limit_reached");
    }

    @Test
    void executeBlocking_invalidResult_throws502_withoutGateRelease() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenReturn(mock(EventKind.class));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(5);
        CustomRestA2ABridge bridge = newBridge(handler, gate);

        assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true)))
                .isInstanceOfSatisfying(CustomRestFailure.class,
                        f -> assertThat(f.getHttpStatus()).isEqualTo(502));

        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void executeStream_exception_withoutGateRelease() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSendStream(any(), any())).thenThrow(new RuntimeException("stream failed"));
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(5);
        CustomRestA2ABridge bridge = newStreamingBridge(handler, gate);

        assertThatThrownBy(() -> bridge.executeStream(bridge.prepare(context(), true)))
                .isInstanceOf(CustomRestFailure.class);

        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void executeStream_success_returnsPublisher_withoutGateRelease() {
        RequestHandler handler = mock(RequestHandler.class);
        Flow.Publisher<StreamingEventKind> publisher = subscriber -> {};
        when(handler.onMessageSendStream(any(), any())).thenReturn(publisher);
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(5);
        CustomRestA2ABridge bridge = newStreamingBridge(handler, gate);

        Flow.Publisher<StreamingEventKind> result = bridge.executeStream(bridge.prepare(context(), true));

        assertThat(result).isSameAs(publisher);
        verify(gate, never()).tryAcquire();
        verify(gate, never()).release();
    }

    @Test
    void admissionGateNull_skipsCheck() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenAnswer(invocation -> completedTask());
        ObjectProvider<TaskAdmissionGate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        CustomRestA2ABridge bridge = newBridgeWithoutGate(handler);
        bridge.setAdmissionGateProvider(provider);

        // Execute fully — behavior must be unchanged when no gate bean exists
        Object result = bridge.executeBlocking(bridge.prepare(context(), true));

        assertThat(result).isEqualTo(Map.of("ok", true));
    }

    @Test
    void prepare_servicePresent_stalledProcessor_rejectsWithBusinessCode() {
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety())
                .thenReturn(Optional.of(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE));
        CustomRestA2ABridge bridge = newServiceBridge(mock(RequestHandler.class), service, false);

        assertThatThrownBy(() -> bridge.prepare(context(), true))
                .isInstanceOfSatisfying(CustomRestFailure.class, f -> {
                    assertThat(f.getHttpStatus()).isEqualTo(503);
                    assertThat(f.getCode()).isEqualTo("agent_runtime_unavailable");
                    assertThat(f.getBusinessCode())
                            .isEqualTo(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE);
                });

        verify(service, never()).tryAcquire();
        verify(service, never()).release();
    }

    @Test
    void prepare_servicePresent_quotaExhausted_rejectsWithClassifiedCode() {
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(false);
        when(service.classifyPoolExhaustion())
                .thenReturn(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED);
        CustomRestA2ABridge bridge = newServiceBridge(mock(RequestHandler.class), service, false);

        assertThatThrownBy(() -> bridge.prepare(context(), true))
                .isInstanceOfSatisfying(CustomRestFailure.class, f -> {
                    assertThat(f.getHttpStatus()).isEqualTo(503);
                    assertThat(f.getCode()).isEqualTo("concurrent_limit_reached");
                    assertThat(f.getBusinessCode())
                            .isEqualTo(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED);
                });

        verify(service, never()).release();
    }

    @Test
    void executeBlocking_servicePresent_preAcquiredPermitHandedOver() {
        RequestHandler handler = mock(RequestHandler.class);
        AtomicReference<ServerCallContext> captured = new AtomicReference<>();
        when(handler.onMessageSend(any(), any())).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(1));
            return completedTask();
        });
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        CustomRestA2ABridge bridge = newServiceBridge(handler, service, false);

        Object result = bridge.executeBlocking(bridge.prepare(context(), true));

        assertThat(result).isEqualTo(Map.of("ok", true));
        assertThat(captured.get().getState())
                .containsEntry(TaskAdmissionService.HANDOVER_MARKER_KEY, Boolean.TRUE);
        verify(service, never()).release();
    }

    @Test
    void executeBlocking_servicePresent_syncFailureReturnsPermit() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenThrow(new RuntimeException("boom"));
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        CustomRestA2ABridge bridge = newServiceBridge(handler, service, false);

        assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true)))
                .isInstanceOfSatisfying(CustomRestFailure.class,
                        f -> assertThat(f.getHttpStatus()).isEqualTo(500));

        verify(service).release();
    }

    @Test
    void prepare_servicePresent_failureAfterAcquireReturnsPermit() {
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
        TaskStore store = mock(TaskStore.class);
        when(store.list(any())).thenThrow(new RuntimeException("store unavailable"));
        when(adapter.toA2ARequest(any())).thenReturn(command(false));
        CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class), store, null);
        bridge.setAdmissionServiceProvider(serviceProviderOf(service));

        assertThatThrownBy(() -> bridge.prepare(context(), true)).isInstanceOf(RuntimeException.class);

        verify(service).release();
    }

    @Test
    void executeBlocking_servicePresent_rejectionSurfacesBusinessCode() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenThrow(new A2AError(A2AErrorCodes.INTERNAL.code(),
                "Agent Runtime is temporarily unavailable",
                Map.of("businessCode", TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED)));
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        CustomRestA2ABridge bridge = newServiceBridge(handler, service, false);

        assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true)))
                .isInstanceOfSatisfying(CustomRestFailure.class, f -> {
                    assertThat(f.getHttpStatus()).isEqualTo(503);
                    assertThat(f.getCode()).isEqualTo("concurrent_limit_reached");
                    assertThat(f.getBusinessCode())
                            .isEqualTo(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED);
                });

        verify(service).release();
    }

    @Test
    void executeBlocking_servicePresent_stalledRejectionUnavailableCode() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenThrow(new A2AError(A2AErrorCodes.INTERNAL.code(),
                "Agent Runtime is temporarily unavailable",
                Map.of("businessCode", TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE)));
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        CustomRestA2ABridge bridge = newServiceBridge(handler, service, false);

        assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true)))
                .isInstanceOfSatisfying(CustomRestFailure.class, f -> {
                    assertThat(f.getHttpStatus()).isEqualTo(503);
                    assertThat(f.getCode()).isEqualTo("agent_runtime_unavailable");
                    assertThat(f.getBusinessCode())
                            .isEqualTo(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE);
                });
    }

    @Test
    void executeStream_servicePresent_syncFailureReturnsPermit() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSendStream(any(), any())).thenThrow(new RuntimeException("stream failed"));
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        CustomRestA2ABridge bridge = newServiceBridge(handler, service, true);

        assertThatThrownBy(() -> bridge.executeStream(bridge.prepare(context(), true)))
                .isInstanceOf(CustomRestFailure.class);

        verify(service).release();
    }

    @Test
    void serviceWinsOverLegacyGateWhenBothPresent() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenAnswer(invocation -> completedTask());
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(1);
        when(gate.currentCount()).thenReturn(1);
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        CustomRestA2ABridge bridge = newServiceBridge(handler, service, false);
        bridge.setAdmissionGateProvider(gateProviderOf(gate));

        Object result = bridge.executeBlocking(bridge.prepare(context(), true));

        assertThat(result).isEqualTo(Map.of("ok", true));
        verify(gate, never()).tryAcquire();
        verify(service, never()).release();
    }

    private static CustomRestA2ABridge newBridge(RequestHandler handler, TaskAdmissionGate gate) {
        return configureBridge(handler, gate, false);
    }

    private static CustomRestA2ABridge newStreamingBridge(RequestHandler handler, TaskAdmissionGate gate) {
        return configureBridge(handler, gate, true);
    }

    private static CustomRestA2ABridge newBridgeWithoutGate(RequestHandler handler) {
        CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
        TaskStore store = mock(TaskStore.class);
        when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
        when(adapter.toA2ARequest(any())).thenReturn(command(false));
        when(adapter.fromA2ATask(any(), any())).thenReturn(Map.of("ok", true));
        return new CustomRestA2ABridge(adapter, handler, store, null);
    }

    private static CustomRestA2ABridge configureBridge(RequestHandler handler, TaskAdmissionGate gate,
            boolean stream) {
        CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
        TaskStore store = mock(TaskStore.class);
        when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
        when(adapter.toA2ARequest(any())).thenReturn(command(stream));
        when(adapter.fromA2ATask(any(), any())).thenReturn(Map.of("ok", true));
        CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);
        ObjectProvider<TaskAdmissionGate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gate);
        bridge.setAdmissionGateProvider(provider);
        return bridge;
    }

    private static CustomRestA2ABridge newServiceBridge(RequestHandler handler,
            TaskAdmissionService service, boolean stream) {
        CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
        TaskStore store = mock(TaskStore.class);
        when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
        when(adapter.toA2ARequest(any())).thenReturn(command(stream));
        when(adapter.fromA2ATask(any(), any())).thenReturn(Map.of("ok", true));
        CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);
        bridge.setAdmissionServiceProvider(serviceProviderOf(service));
        return bridge;
    }

    private static ObjectProvider<TaskAdmissionService> serviceProviderOf(TaskAdmissionService service) {
        ObjectProvider<TaskAdmissionService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        return provider;
    }

    private static ObjectProvider<TaskAdmissionGate> gateProviderOf(TaskAdmissionGate gate) {
        ObjectProvider<TaskAdmissionGate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gate);
        return provider;
    }

    private static CustomRestProtocolAdapter.A2ASendCommand command(boolean stream) {
        Message msg = Message.builder().role(Message.Role.ROLE_USER)
                .parts(new TextPart("hello")).messageId("msg-1")
                .contextId("conv-1").build();
        MessageSendParams params = MessageSendParams.builder().message(msg).build();
        return new CustomRestProtocolAdapter.A2ASendCommand(params, stream);
    }

    private static CustomRestProtocolAdapter.Context context() {
        return new CustomRestProtocolAdapter.Context(Map.of(), Map.of("id", "42"), Map.of(), Map.of("input", "x"));
    }

    private static Task completedTask() {
        return Task.builder().id("task-1").contextId("conv-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
    }
}
