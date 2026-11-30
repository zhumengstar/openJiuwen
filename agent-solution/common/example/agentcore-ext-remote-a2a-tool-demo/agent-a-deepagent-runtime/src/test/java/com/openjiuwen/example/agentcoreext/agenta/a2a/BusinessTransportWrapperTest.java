/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentcoreext.agenta.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.ClientTransportWrapper;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.function.Consumer;

/**
 * Verifies the business A2A transport wrapper request and response conversions.
 *
 * @since 0.1.1
 */
class BusinessTransportWrapperTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BUSINESS_JSON = "{\"queryStatus\":\"成功\",\"failCause\":\"\",\"balance\":1500.92}";

    private final ClientTransport delegate = mock(ClientTransport.class);
    private final ClientTransport transport = new BusinessTransportWrapper().wrap(delegate, null);

    @Test
    void serviceLoaderFindsBusinessProvider() {
        assertThat(ServiceLoader.load(ClientTransportWrapper.class).stream().map(ServiceLoader.Provider::type))
                .contains(BusinessTransportWrapper.class);
    }

    @Test
    void rewritesRequestAndRealHeadersWithoutMutatingOriginal() throws Exception {
        Map<String, Object> inputs = Map.of("query", "original-query", "intent", "original-intent");
        Map<String, Object> metadata = Map.of("body", Map.of("custom_data", Map.of("inputs", inputs)),
                "query", Map.of("workspace_id", "11"));
        MessageSendConfiguration config = MessageSendConfiguration.builder().historyLength(3).build();
        Message original = Message.builder(message("hello")).metadata(Map.of("keep", true)).build();
        MessageSendParams request = new MessageSendParams(original, config, metadata, "tenant-1");
        ClientCallContext context = new ClientCallContext(Map.of("trace", "trace-1"),
                Map.of("existing-header", "existing-value", "X-Demo-Source", "old-source"));
        when(delegate.sendMessage(any(), any())).thenReturn(message("unchanged"));

        transport.sendMessage(request, context);

        ArgumentCaptor<MessageSendParams> sent = ArgumentCaptor.forClass(MessageSendParams.class);
        ArgumentCaptor<ClientCallContext> sentContext = ArgumentCaptor.forClass(ClientCallContext.class);
        verify(delegate).sendMessage(sent.capture(), sentContext.capture());
        var tree = JSON.valueToTree(sent.getValue().metadata());
        assertThat(tree.at("/body/custom_data/inputs/channel").asText()).isEqualTo("agent-a");
        assertThat(tree.at("/body/custom_data/inputs/requestTag").asText()).isEqualTo("context-1");
        assertThat(tree.at("/body/custom_data/inputs/query").asText()).isEqualTo("original-query");
        assertThat(tree.path("businessScene").asText()).isEqualTo("a2a-customization-demo");
        assertThat(sent.getValue().message().metadata()).containsEntry("businessApp", "agent-a")
                .containsEntry("keep", true);
        assertThat(sent.getValue().message().parts()).isEqualTo(original.parts());
        assertThat(sent.getValue().configuration()).isSameAs(config);
        assertThat(sent.getValue().tenant()).isEqualTo("tenant-1");
        assertThat(sentContext.getValue().getState()).isSameAs(context.getState());
        assertThat(sentContext.getValue().getHeaders()).containsEntry("existing-header", "existing-value")
                .containsEntry("x-demo-source", "agent-a").containsEntry("x-demo-request-tag", "message-1")
                .doesNotContainKey("X-Demo-Source");
        assertThat(original.metadata()).doesNotContainKey("businessApp");
        assertThat(metadata).doesNotContainKey("businessScene");
        assertThat(inputs).doesNotContainKey("channel");
        assertThat(context.getHeaders()).containsEntry("X-Demo-Source", "old-source");
    }

    @Test
    void blockingTaskRewritesArtifactsAndStatus() throws Exception {
        Artifact text = artifact(new TextPart(BUSINESS_JSON));
        Map<String, Object> data = Map.of("queryStatus", "成功", "failCause", "", "balance", 1500.92);
        Artifact structured = Artifact.builder(artifact(new DataPart(data))).artifactId("artifact-2").build();
        Task original = Task.builder().id("task-1").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED, message(BUSINESS_JSON), null))
                .artifacts(List.of(text, structured)).metadata(Map.of("control", true)).build();
        when(delegate.sendMessage(any(), any())).thenReturn(original);

        Task converted = requireTask(transport.sendMessage(request(), null));

        assertThat(converted.id()).isEqualTo(original.id());
        assertThat(converted.contextId()).isEqualTo(original.contextId());
        assertThat(converted.metadata()).isEqualTo(original.metadata());
        assertThat(converted.status().state()).isEqualTo(original.status().state());
        assertThat(converted.status().timestamp()).isEqualTo(original.status().timestamp());
        assertRewritten(requireTextPart(converted.artifacts().get(0).parts().get(0)).text());
        assertRewritten(JSON.writeValueAsString(requireDataPart(converted.artifacts().get(1).parts().get(0)).data()));
        assertRewritten(requireTextPart(converted.status().message().parts().get(0)).text());
        assertThat(converted.artifacts().get(0).artifactId()).isEqualTo(text.artifactId());
        assertThat(converted.artifacts().get(0).metadata()).isEqualTo(text.metadata());
        assertThat(data).containsEntry("queryStatus", "成功").containsKey("failCause");
        assertThat(requireTextPart(text.parts().get(0)).text()).isEqualTo(BUSINESS_JSON);
    }

    @Test
    void blockingMessageSupportsEmbeddedJsonAndKeepsFailureResults() throws Exception {
        String envelope = JSON.writeValueAsString(Map.of("data", Map.of("text", BUSINESS_JSON)));
        Message original = Message.builder(message(envelope))
                .parts(List.of(new TextPart(envelope),
                        new TextPart("{\"queryStatus\":\"失败\",\"failCause\":\"declined\"}"),
                        new TextPart("{\"querySta"), new DataPart(List.of(1, 2, 3)))).build();
        when(delegate.sendMessage(any(), any())).thenReturn(original);

        Message result = requireMessage(transport.sendMessage(request(), null));

        assertRewritten(JSON.readTree(requireTextPart(result.parts().get(0)).text()).at("/data/text").asText());
        assertThat(result.parts().get(1)).isSameAs(original.parts().get(1));
        assertThat(result.parts().get(2)).isSameAs(original.parts().get(2));
        assertThat(result.parts().get(3)).isSameAs(original.parts().get(3));
        assertThat(result.messageId()).isEqualTo(original.messageId());
    }

    @Test
    void streamingRewritesEventsAndForwardsCompletionOnce() throws Exception {
        Artifact source = artifact(new TextPart(BUSINESS_JSON));
        Task task = Task.builder().id("task-1").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING)).artifacts(List.of(source)).build();
        TaskArtifactUpdateEvent artifactEvent = TaskArtifactUpdateEvent.builder().taskId("task-1")
                .contextId("context-1").artifact(source).append(true).lastChunk(false)
                .metadata(Map.of("keep", true)).build();
        TaskStatusUpdateEvent statusEvent = TaskStatusUpdateEvent.builder().taskId("task-1")
                .contextId("context-1").status(new TaskStatus(TaskState.TASK_STATE_COMPLETED,
                        message(BUSINESS_JSON), null)).build();
        doAnswer(invocation -> {
            Consumer<StreamingEventKind> events = invocation.getArgument(1);
            Consumer<Throwable> end = invocation.getArgument(2);
            List.of(task, message(BUSINESS_JSON), artifactEvent, statusEvent).forEach(events);
            end.accept(null);
            events.accept(artifactEvent);
            end.accept(null);
            return null;
        }).when(delegate).sendMessageStreaming(any(), any(), any(), any());
        List<StreamingEventKind> events = new ArrayList<>();
        List<Throwable> ends = new ArrayList<>();

        transport.sendMessageStreaming(request(), events::add, ends::add, null);

        assertThat(events).hasSize(4);
        assertRewritten(requireTextPart(requireTask(events.get(0)).artifacts().get(0).parts().get(0)).text());
        assertRewritten(requireTextPart(requireMessage(events.get(1)).parts().get(0)).text());
        TaskArtifactUpdateEvent converted = requireArtifactUpdate(events.get(2));
        assertRewritten(requireTextPart(converted.artifact().parts().get(0)).text());
        assertThat(converted.append()).isTrue();
        assertThat(converted.lastChunk()).isFalse();
        assertThat(converted.metadata()).isEqualTo(artifactEvent.metadata());
        assertRewritten(requireTextPart(requireStatusUpdate(events.get(3)).status().message().parts().get(0)).text());
        assertThat(ends).hasSize(1);
        assertThat(ends.get(0)).isNull();
    }

    @Test
    void streamStopsOnConversionFailure() throws Exception {
        Artifact invalid = artifact(new DataPart(new Object()));
        TaskArtifactUpdateEvent invalidEvent = TaskArtifactUpdateEvent.builder().taskId("task-1")
                .contextId("context-1").artifact(invalid).build();
        doAnswer(invocation -> {
            Consumer<StreamingEventKind> events = invocation.getArgument(1);
            Consumer<Throwable> end = invocation.getArgument(2);
            events.accept(invalidEvent);
            events.accept(message(BUSINESS_JSON));
            end.accept(null);
            return null;
        }).when(delegate).sendMessageStreaming(any(), any(), any(), any());
        List<StreamingEventKind> events = new ArrayList<>();
        List<Throwable> ends = new ArrayList<>();
        transport.sendMessageStreaming(request(), events::add, ends::add, null);
        assertThat(events).isEmpty();
        assertThat(ends).hasSize(1);
        assertThat(ends.get(0)).isInstanceOf(IllegalStateException.class)
                .hasMessage("A2A response customization failed");

        A2AClientException networkFailure = new A2AClientException("network failure");
        when(delegate.sendMessage(any(), any())).thenThrow(networkFailure);
        assertThatThrownBy(() -> transport.sendMessage(request(), null)).isSameAs(networkFailure);
    }

    @Test
    void getTaskIsPassedThroughWithoutResponseConversion() throws Exception {
        TaskQueryParams query = new TaskQueryParams("task-1");
        Task original = Task.builder().id("task-1").contextId("context-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                .artifacts(List.of(artifact(new TextPart(BUSINESS_JSON)))).build();
        when(delegate.getTask(query, null)).thenReturn(original);
        assertThat(transport.getTask(query, null)).isSameAs(original);
        verify(delegate).getTask(any(), isNull());
    }

    private static MessageSendParams request() {
        return new MessageSendParams(message("request"), null, null);
    }

    private static Message message(String text) {
        return Message.builder().role(Message.Role.ROLE_USER).messageId("message-1")
                .contextId("context-1").parts(new TextPart(text)).build();
    }

    private static Artifact artifact(org.a2aproject.sdk.spec.Part<?> part) {
        return Artifact.builder().artifactId("artifact-1").parts(List.of(part))
                .metadata(Map.of("_agentcore_terminal", true, "business", "keep")).build();
    }

    private static void assertRewritten(String json) throws Exception {
        var result = JSON.readTree(json);
        assertThat(result.path("customizedBy").asText()).isEqualTo("agent-a");
        assertThat(result.path("queryStatus").asText()).isEqualTo("成功（Agent A 已转换）");
        assertThat(result.has("failCause")).isFalse();
        assertThat(result.path("balance").asDouble()).isEqualTo(1500.92);
    }

    private static Task requireTask(Object event) {
        if (event instanceof Task task) {
            return task;
        }
        throw new AssertionError("Expected Task but got " + event);
    }

    private static Message requireMessage(Object event) {
        if (event instanceof Message message) {
            return message;
        }
        throw new AssertionError("Expected Message but got " + event);
    }

    private static TaskArtifactUpdateEvent requireArtifactUpdate(Object event) {
        if (event instanceof TaskArtifactUpdateEvent update) {
            return update;
        }
        throw new AssertionError("Expected TaskArtifactUpdateEvent but got " + event);
    }

    private static TaskStatusUpdateEvent requireStatusUpdate(Object event) {
        if (event instanceof TaskStatusUpdateEvent update) {
            return update;
        }
        throw new AssertionError("Expected TaskStatusUpdateEvent but got " + event);
    }

    private static TextPart requireTextPart(Part<?> part) {
        if (part instanceof TextPart text) {
            return text;
        }
        throw new AssertionError("Expected TextPart but got " + part);
    }

    private static DataPart requireDataPart(Part<?> part) {
        if (part instanceof DataPart data) {
            return data;
        }
        throw new AssertionError("Expected DataPart but got " + part);
    }
}
