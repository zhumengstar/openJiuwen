/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies Custom REST request bridging and runtime error mapping.
 *
 * @since 0.1.0
 */
class CustomRestA2ABridgeTest {
        @Test
        void preservesBusinessConversationIdForTaskLookupAndRequestHandler() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                RequestHandler handler = mock(RequestHandler.class);
                TaskStore store = mock(TaskStore.class);
                when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
                Message original = Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("hello"))
                                .messageId("message-id").contextId("external-conversation")
                                .metadata(Map.of("message", "kept")).build();
                MessageSendParams params = MessageSendParams.builder().message(original)
                                .metadata(Map.of("request", "kept")).tenant("tenant").build();
                when(adapter.toA2ARequest(any()))
                                .thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(params, false));
                Task result = Task.builder().id("task").contextId("context")
                                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).history(List.of()).build();
                when(handler.onMessageSend(any(), any())).thenReturn(result);
                when(adapter.fromA2ATask(result, context())).thenReturn(Map.of("ok", true));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);

                assertThat(bridge.executeBlocking(bridge.prepare(context(), true))).isEqualTo(Map.of("ok", true));

                ArgumentCaptor<ListTasksParams> listParamsCaptor = ArgumentCaptor.forClass(ListTasksParams.class);
                ArgumentCaptor<MessageSendParams> paramsCaptor = ArgumentCaptor.forClass(MessageSendParams.class);
                ArgumentCaptor<org.a2aproject.sdk.server.ServerCallContext> contextCaptor = ArgumentCaptor
                                .forClass(org.a2aproject.sdk.server.ServerCallContext.class);
                verify(store).list(listParamsCaptor.capture());
                verify(handler).onMessageSend(paramsCaptor.capture(), contextCaptor.capture());
                assertThat(listParamsCaptor.getValue().contextId()).isEqualTo("external-conversation");
                assertThat(paramsCaptor.getValue()).isSameAs(params);
                assertThat(paramsCaptor.getValue().message().contextId()).isEqualTo("external-conversation");
                assertThat(paramsCaptor.getValue().message().metadata()).containsEntry("message", "kept");
                assertThat(paramsCaptor.getValue().metadata()).containsEntry("request", "kept");
                assertThat(paramsCaptor.getValue().tenant()).isEqualTo("tenant");
                assertThat(contextCaptor.getValue().getState()).containsEntry(CustomRestA2ABridge.STREAM_STATE_KEY,
                                false);
        }

        @Test
        void rebuildsParamsOnlyWhenAddingResolvedTaskId() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                TaskStore store = mock(TaskStore.class);
                Task resumable = Task.builder().id("resumable").contextId("conversation")
                                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).history(List.of()).build();
                when(store.list(any())).thenReturn(new ListTasksResult(List.of(resumable)));
                when(store.get("resumable")).thenReturn(resumable);
                Message original = Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("continue"))
                                .messageId("message-id").contextId("conversation").build();
                MessageSendParams params = MessageSendParams.builder().message(original)
                                .metadata(Map.of("request", "kept")).tenant("tenant").build();
                when(adapter.toA2ARequest(any()))
                                .thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(params, false));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class), store, null);

                CustomRestA2ABridge.Prepared prepared = bridge.prepare(context(), true);

                assertThat(prepared.params()).isNotSameAs(params);
                assertThat(prepared.params().message().taskId()).isEqualTo("resumable");
                assertThat(prepared.params().message().contextId()).isEqualTo("conversation");
                assertThat(prepared.params().metadata()).containsEntry("request", "kept");
                assertThat(prepared.params().tenant()).isEqualTo("tenant");
                bridge.release(prepared);
        }

        @Test
        void validatesConversationBeforeAcquiringReservation() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                Message message = Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("hello"))
                                .contextId(" ").build();
                when(adapter.toA2ARequest(any())).thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(
                                MessageSendParams.builder().message(message).build(), false));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.prepare(context(), true)).isInstanceOf(CustomRestFailure.class)
                                .extracting("code").isEqualTo("invalid_custom_request");
        }

        @Test
        void doesNotWrapUnexpectedRequestMappingFailure() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                IllegalStateException failure = new IllegalStateException("adapter bug");
                when(adapter.toA2ARequest(any())).thenThrow(failure);
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.prepare(context(), true)).isSameAs(failure);
        }

        @Test
        void releasesBlockingReservationBeforeProjectingTheResponse() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                RequestHandler handler = mock(RequestHandler.class);
                TaskStore store = mock(TaskStore.class);
                when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
                Message message = Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("hello"))
                                .contextId("conversation").build();
                var command = new CustomRestProtocolAdapter.A2ASendCommand(
                                MessageSendParams.builder().message(message).build(), false);
                when(adapter.toA2ARequest(any())).thenReturn(command);
                Task task = Task.builder().id("task").contextId("context")
                                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).history(List.of()).build();
                when(handler.onMessageSend(any(), any())).thenReturn(task);
                AtomicReference<CustomRestA2ABridge> bridgeRef = new AtomicReference<>();
                AtomicReference<CustomRestA2ABridge.Prepared> next = new AtomicReference<>();
                when(adapter.fromA2ATask(task, context())).thenAnswer(invocation -> {
                        next.set(bridgeRef.get().prepare(context(), true));
                        return Map.of("ok", true);
                });
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);
                bridgeRef.set(bridge);

                assertThat(bridge.executeBlocking(bridge.prepare(context(), true))).isEqualTo(Map.of("ok", true));
                bridge.release(next.get());
        }

        @Test
        void mapsUnexpectedRequestHandlerFailureToStableFrameworkError() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                RequestHandler handler = mock(RequestHandler.class);
                TaskStore store = mock(TaskStore.class);
                when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
                Message message = Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("hello"))
                                .contextId("conversation").build();
                when(adapter.toA2ARequest(any())).thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(
                                MessageSendParams.builder().message(message).build(), false));
                when(handler.onMessageSend(any(), any())).thenThrow(new IllegalStateException("internal detail"));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);

                assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true)))
                                .isInstanceOf(CustomRestFailure.class).extracting("code")
                                .isEqualTo("adapter_execution_failed");
        }

        @Test
        void mapsWrappedStreamingA2AErrorWithoutLeakingItsMessage() {
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(mock(CustomRestProtocolAdapter.class),
                                mock(RequestHandler.class), mock(TaskStore.class), null);

                CustomRestFailure failure = bridge.streamFailure(new java.util.concurrent.CompletionException(
                                new A2AError(-32602, "sensitive detail", Map.of())));

                assertThat(failure.getHttpStatus()).isEqualTo(422);
                assertThat(failure.getCode()).isEqualTo("a2a_-32602");
                assertThat(failure.getMessage()).doesNotContain("sensitive detail");
        }

        @Test
        void doesNotSwallowUnexpectedErrorProjectionFailure() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                IllegalStateException failure = new IllegalStateException("adapter bug");
                when(adapter.fromError(any(), any())).thenThrow(failure);
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.projectError(new CustomRestFailure(500, "error", "message"), context()))
                                .isSameAs(failure);
        }

        @Test
        void doesNotSwallowUnexpectedStreamErrorProjectionFailure() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                IllegalStateException failure = new IllegalStateException("adapter bug");
                when(adapter.fromStreamError(any(), any())).thenThrow(failure);
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.projectStreamError(new CustomRestFailure(500, "error", "message"),
                                context())).isSameAs(failure);
        }

        @Test
        void doesNotWrapUnexpectedStreamEventProjectionFailure() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                IllegalStateException failure = new IllegalStateException("adapter bug");
                Task event = Task.builder().id("task").contextId("context")
                                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).history(List.of()).build();
                when(adapter.fromA2AStreamEvent(event, context())).thenThrow(failure);
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.projectEvent(event, context())).isSameAs(failure);
        }

        @Test
        void doesNotWrapUnexpectedTaskProjectionFailure() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                RequestHandler handler = mock(RequestHandler.class);
                TaskStore store = mock(TaskStore.class);
                when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
                Message message = Message.builder().role(Message.Role.ROLE_USER).parts(new TextPart("hello"))
                                .contextId("conversation").build();
                when(adapter.toA2ARequest(any())).thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(
                                MessageSendParams.builder().message(message).build(), false));
                Task task = Task.builder().id("task").contextId("context")
                                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).history(List.of()).build();
                when(handler.onMessageSend(any(), any())).thenReturn(task);
                IllegalStateException failure = new IllegalStateException("adapter bug");
                when(adapter.fromA2ATask(task, context())).thenThrow(failure);
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);

                assertThatThrownBy(() -> bridge.executeBlocking(bridge.prepare(context(), true))).isSameAs(failure);
        }

        @Test
        void rejectsAdapterProducedInvalidBase64RawPartBeforeRequestHandler() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                Message message = Message.builder().role(Message.Role.ROLE_USER)
                                .parts(List.of(new org.a2aproject.sdk.spec.FilePart(
                                                new org.a2aproject.sdk.spec.FileWithBytes("application/pdf",
                                                                "report.pdf", "not-base64!!"),
                                                null)))
                                .contextId("conversation").build();
                when(adapter.toA2ARequest(any())).thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(
                                MessageSendParams.builder().message(message).build(), false));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.prepare(context(), true))
                                .isInstanceOfSatisfying(CustomRestFailure.class, failure -> {
                                        assertThat(failure.getHttpStatus()).isEqualTo(400);
                                        assertThat(failure.getCode()).isEqualTo("invalid_custom_request");
                                });
        }

        @Test
        void rejectsAdapterProducedNonHttpUrlPartBeforeRequestHandler() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                Message message = Message.builder().role(Message.Role.ROLE_USER)
                                .parts(List.of(new org.a2aproject.sdk.spec.FilePart(
                                                new org.a2aproject.sdk.spec.FileWithUri("application/pdf", "report.pdf",
                                                                "ftp://example.com/report.pdf"),
                                                null)))
                                .contextId("conversation").build();
                when(adapter.toA2ARequest(any())).thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(
                                MessageSendParams.builder().message(message).build(), false));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.prepare(context(), true))
                                .isInstanceOfSatisfying(CustomRestFailure.class, failure -> {
                                        assertThat(failure.getHttpStatus()).isEqualTo(400);
                                        assertThat(failure.getCode()).isEqualTo("invalid_custom_request");
                                });
        }

        @Test
        void rejectsAdapterProducedOversizeMetadataBeforeRequestHandler() {
                // part metadata 必须进入规范化结果，共享卫生规则（含 16KB metadata 上限）才能对
                // custom-rest 产生的 part 生效；否则校验契约与标准 /a2a 入口不一致
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                Map<String, Object> oversizeMetadata = Map.of("blob", "x".repeat(20 * 1024));
                Message message = Message.builder().role(Message.Role.ROLE_USER)
                                .parts(List.of(new org.a2aproject.sdk.spec.DataPart(Map.of("k", "v"),
                                                oversizeMetadata)))
                                .contextId("conversation").build();
                when(adapter.toA2ARequest(any())).thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(
                                MessageSendParams.builder().message(message).build(), false));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, mock(RequestHandler.class),
                                mock(TaskStore.class), null);

                assertThatThrownBy(() -> bridge.prepare(context(), true))
                                .isInstanceOfSatisfying(CustomRestFailure.class, failure -> {
                                        assertThat(failure.getHttpStatus()).isEqualTo(400);
                                        assertThat(failure.getCode()).isEqualTo("invalid_custom_request");
                                        assertThat(failure.getMessage()).contains("metadata");
                                });
        }

        @Test
        void acceptsValidFilePartsAndForwardsThemToRequestHandler() {
                CustomRestProtocolAdapter adapter = mock(CustomRestProtocolAdapter.class);
                RequestHandler handler = mock(RequestHandler.class);
                TaskStore store = mock(TaskStore.class);
                when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
                Message message = Message.builder().role(Message.Role.ROLE_USER)
                                .parts(List.of(new org.a2aproject.sdk.spec.FilePart(
                                                new org.a2aproject.sdk.spec.FileWithBytes("application/pdf",
                                                                "report.pdf", "aGVsbG8="),
                                                null)))
                                .contextId("conversation").build();
                MessageSendParams params = MessageSendParams.builder().message(message).build();
                when(adapter.toA2ARequest(any()))
                                .thenReturn(new CustomRestProtocolAdapter.A2ASendCommand(params, false));
                CustomRestA2ABridge bridge = new CustomRestA2ABridge(adapter, handler, store, null);

                CustomRestA2ABridge.Prepared prepared = bridge.prepare(context(), true);

                assertThat(prepared.params()).isSameAs(params);
        }

        private static CustomRestProtocolAdapter.Context context() {
                return new CustomRestProtocolAdapter.Context(Map.of(), Map.of("id", "42"), Map.of(),
                                Map.of("input", "x"));
        }
}
