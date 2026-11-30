/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.bus.consumer.a2a.RequestHandlerBusA2aBridge;
import com.openjiuwen.service.bus.consumer.model.AgentBusEventEnvelope;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;

/**
 * Unit tests for the front admission (pre-acquire and handover) in
 * {@link RequestHandlerBusA2aBridge} — the bridge acquires a permit via
 * {@link TaskAdmissionService} before dispatching to the shared
 * RequestHandler and hands it over through the call-context marker, so a
 * bus-continuation request rejected at the bridge never enters the SDK
 * pipeline (no FAILED transcription of the original task).
 *
 * @since 0.1.4
 */
class RequestHandlerBusA2aBridgeAdmissionTest {
    @Test
    void frontAdmissionHandsOverPreAcquiredPermitToHandler() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenReturn(completedTask());
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        RequestHandlerBusA2aBridge bridge = newBridge(handler, service);

        var result = bridge.handle(event(), sendMessagePayload());

        assertThat(result.task().id()).isEqualTo("task-1");
        ArgumentCaptor<ServerCallContext> context = ArgumentCaptor.forClass(ServerCallContext.class);
        verify(handler).onMessageSend(any(), context.capture());
        assertThat(context.getValue().getState())
                .containsEntry(TaskAdmissionService.HANDOVER_MARKER_KEY, Boolean.TRUE);
        verify(service).tryAcquire();
        verify(service, never()).release();
    }

    @Test
    void stalledEventProcessorRejectsBeforeDispatchWithBusinessCode() {
        RequestHandler handler = mock(RequestHandler.class);
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety())
                .thenReturn(Optional.of(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE));
        RequestHandlerBusA2aBridge bridge = newBridge(handler, service);

        assertThatThrownBy(() -> bridge.handle(event(), sendMessagePayload()))
                .isInstanceOfSatisfying(RequestHandlerBusA2aBridge.A2ARequestFailure.class, failure -> {
                    assertThat(failure.error().getCode()).isEqualTo(A2AErrorCodes.INTERNAL.code());
                    assertThat(failure.error().getMessage()).isEqualTo("Agent Runtime is temporarily unavailable");
                    assertThat(failure.error().getDetails())
                            .containsEntry("businessCode",
                                    TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE);
                });

        verify(service, never()).tryAcquire();
        verify(handler, never()).onMessageSend(any(), any());
        verify(handler, never()).onMessageSendStream(any(), any());
    }

    @Test
    void quotaExhaustionClassifiedAsOverloaded() {
        RequestHandler handler = mock(RequestHandler.class);
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(false);
        when(service.classifyPoolExhaustion())
                .thenReturn(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED);
        RequestHandlerBusA2aBridge bridge = newBridge(handler, service);

        assertThatThrownBy(() -> bridge.handle(event(), sendMessagePayload()))
                .isInstanceOfSatisfying(RequestHandlerBusA2aBridge.A2ARequestFailure.class,
                        failure -> assertThat(failure.error().getDetails())
                                .containsEntry("businessCode",
                                        TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED));

        verify(handler, never()).onMessageSend(any(), any());
        verify(service, never()).release();
    }

    @Test
    void syncFailureBeforeAdoptionReturnsPermit() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any()))
                .thenThrow(new org.a2aproject.sdk.spec.A2AError(-32000, "task not found", null));
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(true);
        RequestHandlerBusA2aBridge bridge = newBridge(handler, service);

        assertThatThrownBy(() -> bridge.handle(event(), sendMessagePayload()))
                .isInstanceOf(RequestHandlerBusA2aBridge.A2ARequestFailure.class);

        verify(service).release();
        ArgumentCaptor<ServerCallContext> context = ArgumentCaptor.forClass(ServerCallContext.class);
        verify(handler).onMessageSend(any(), context.capture());
        assertThat(context.getValue().getState()).doesNotContainKey(TaskAdmissionService.HANDOVER_MARKER_KEY);
    }

    @Test
    void serviceAbsentFallsBackToExecutorAuthoritative() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenReturn(completedTask());
        RequestHandlerBusA2aBridge bridge = newBridge(handler, null);

        var result = bridge.handle(event(), sendMessagePayload());

        assertThat(result.task().id()).isEqualTo("task-1");
        ArgumentCaptor<ServerCallContext> context = ArgumentCaptor.forClass(ServerCallContext.class);
        verify(handler).onMessageSend(any(), context.capture());
        assertThat(context.getValue().getState()).doesNotContainKey(TaskAdmissionService.HANDOVER_MARKER_KEY);
    }

    private static RequestHandlerBusA2aBridge newBridge(RequestHandler handler, TaskAdmissionService service) {
        return new RequestHandlerBusA2aBridge(() -> handler, () -> null,
                () -> service);
    }

    private static byte[] sendMessagePayload() {
        return ("{\"jsonrpc\":\"2.0\",\"id\":\"request-1\",\"method\":\"SendMessage\",\"params\":{\"message\":{"
                + "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hi\"}],\"messageId\":\"m1\"}}}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static AgentBusEventEnvelope event() {
        return new AgentBusEventEnvelope("CLIENT_INVOCATION_REQUESTED", "message-1", "tenant-a", "source",
                "runtime-a", null, "corr-1", "trace-1", "idem-1", Instant.now().plusSeconds(60), new byte[]{1},
                null);
    }

    private static Task completedTask() {
        return Task.builder().id("task-1").contextId("ctx")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
    }
}
