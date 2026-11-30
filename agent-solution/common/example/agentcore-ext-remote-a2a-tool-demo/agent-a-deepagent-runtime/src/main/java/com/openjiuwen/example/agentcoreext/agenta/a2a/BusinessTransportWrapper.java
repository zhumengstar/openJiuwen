/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentcoreext.agenta.a2a;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.ClientTransportConfig;
import org.a2aproject.sdk.client.transport.spi.ClientTransportWrapper;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Business-owned SDK extension. No Runtime or SDK source changes are needed.
 * Converts send responses before the SDK tracks/aggregates streaming artifacts.
 *
 * @since 0.1.1
 */
public final class BusinessTransportWrapper implements ClientTransportWrapper {
    private static final Logger LOG = LoggerFactory.getLogger(BusinessTransportWrapper.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEMO = "a2a-customization-demo";

    @Override
    public ClientTransport wrap(ClientTransport transport, ClientTransportConfig<?> config) {
        LOG.info("Agent A installed business A2A transport wrapper");
        return new BusinessTransport(transport);
    }

    private static final class BusinessTransport implements ClientTransport {
        private final ClientTransport delegate;

        private BusinessTransport(ClientTransport delegate) {
            this.delegate = delegate;
        }

        @Override
        public EventKind sendMessage(MessageSendParams request, @Nullable ClientCallContext context)
                throws A2AClientException {
            MessageSendParams outgoing = customizeRequest(request);
            ClientCallContext outgoingContext = customizeHeaders(context, outgoing);
            EventKind incoming = delegate.sendMessage(outgoing, outgoingContext);
            try {
                return customizeResult(incoming);
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("A2A response customization failed", ex);
            }
        }

        @Override
        public void sendMessageStreaming(MessageSendParams request,
                Consumer<StreamingEventKind> eventConsumer, Consumer<Throwable> errorConsumer,
                @Nullable ClientCallContext context) throws A2AClientException {
            MessageSendParams outgoing = customizeRequest(request);
            ClientCallContext outgoingContext = customizeHeaders(context, outgoing);
            AtomicBoolean stopped = new AtomicBoolean();
            // null is the SDK's normal stream-completion signal; forward it exactly once.
            Consumer<Throwable> forwardEnd = error -> {
                if (stopped.compareAndSet(false, true)) {
                    errorConsumer.accept(error);
                }
            };
            Consumer<StreamingEventKind> rewriteEvent = event -> {
                if (stopped.get()) {
                    return;
                }
                StreamingEventKind converted;
                try {
                    converted = customizeStreamingEvent(event);
                } catch (IllegalArgumentException ex) {
                    forwardEnd.accept(new IllegalStateException("A2A response customization failed", ex));
                    return;
                }
                eventConsumer.accept(converted);
            };
            delegate.sendMessageStreaming(outgoing, rewriteEvent, forwardEnd, outgoingContext);
        }

        // All other operations keep their original behavior.
        @Override
        public Task getTask(TaskQueryParams request, @Nullable ClientCallContext context)
                throws A2AClientException {
            return delegate.getTask(request, context);
        }

        @Override
        public Task cancelTask(CancelTaskParams request, @Nullable ClientCallContext context)
                throws A2AClientException {
            return delegate.cancelTask(request, context);
        }

        @Override
        public ListTasksResult listTasks(ListTasksParams request, @Nullable ClientCallContext context)
                throws A2AClientException {
            return delegate.listTasks(request, context);
        }

        @Override
        public TaskPushNotificationConfig createTaskPushNotificationConfiguration(
                TaskPushNotificationConfig request, @Nullable ClientCallContext context)
                throws A2AClientException {
            return delegate.createTaskPushNotificationConfiguration(request, context);
        }

        @Override
        public TaskPushNotificationConfig getTaskPushNotificationConfiguration(
                GetTaskPushNotificationConfigParams request, @Nullable ClientCallContext context)
                throws A2AClientException {
            return delegate.getTaskPushNotificationConfiguration(request, context);
        }

        @Override
        public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(
                ListTaskPushNotificationConfigsParams request, @Nullable ClientCallContext context)
                throws A2AClientException {
            return delegate.listTaskPushNotificationConfigurations(request, context);
        }

        @Override
        public void deleteTaskPushNotificationConfigurations(
                DeleteTaskPushNotificationConfigParams request, @Nullable ClientCallContext context)
                throws A2AClientException {
            delegate.deleteTaskPushNotificationConfigurations(request, context);
        }

        @Override
        public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> eventConsumer,
                Consumer<Throwable> errorConsumer, @Nullable ClientCallContext context)
                throws A2AClientException {
            delegate.subscribeToTask(request, eventConsumer, errorConsumer, context);
        }

        @Override
        public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams request,
                @Nullable ClientCallContext context) throws A2AClientException {
            return delegate.getExtendedAgentCard(request, context);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    // Full request: params.metadata and message.metadata are distinct modification points.
    private static MessageSendParams customizeRequest(MessageSendParams request) {
        try {
            Map<String, Object> metadata = copyMap(request.metadata());
            metadata.put("businessScene", DEMO);
            Map<String, Object> body = copyMap(metadata.get("body"));
            Map<String, Object> customData = copyMap(body.get("custom_data"));
            Map<String, Object> inputs = copyMap(customData.get("inputs"));
            inputs.put("channel", "agent-a");
            inputs.put("requestTag", request.message().contextId());
            customData.put("inputs", inputs);
            body.put("custom_data", customData);
            metadata.put("body", body);

            Map<String, Object> messageMetadata = copyMap(request.message().metadata());
            messageMetadata.put("businessApp", "agent-a");
            Message message = Message.builder(request.message()).metadata(messageMetadata).build();
            LOG.info("Agent A customized request contextId={} added businessScene, businessApp, channel, requestTag",
                    message.contextId());
            // Preserve SDK configuration, task/context identity, original parts and tenant.
            return new MessageSendParams(message, request.configuration(), metadata, request.tenant());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("A2A request customization failed", ex);
        }
    }

    private static ClientCallContext customizeHeaders(@Nullable ClientCallContext context,
            MessageSendParams request) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (context != null && context.getHeaders() != null) {
            headers.putAll(context.getHeaders());
        }
        // These are actual A -> B HTTP headers, not metadata.headers in the JSON body.
        headers.keySet().removeIf(key -> key.equalsIgnoreCase("x-demo-source")
                || key.equalsIgnoreCase("x-demo-request-tag"));
        headers.put("x-demo-source", "agent-a");
        headers.put("x-demo-request-tag", request.message().messageId());
        return new ClientCallContext(context == null ? Map.of() : context.getState(), headers);
    }

    private static Map<String, Object> copyMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
        }
        return result;
    }

    private static EventKind customizeResult(EventKind event) {
        if (event instanceof Task task) {
            return customizeTask(task);
        }
        if (event instanceof Message message) {
            return customizeMessage(message);
        }
        return event;
    }

    private static StreamingEventKind customizeStreamingEvent(StreamingEventKind event) {
        if (event instanceof Task task) {
            return customizeTask(task);
        }
        if (event instanceof Message message) {
            return customizeMessage(message);
        }
        if (event instanceof TaskArtifactUpdateEvent update) {
            return TaskArtifactUpdateEvent.builder(update)
                    .artifact(customizeArtifact(update.artifact())).build();
        }
        if (event instanceof TaskStatusUpdateEvent update) {
            return TaskStatusUpdateEvent.builder(update).status(customizeStatus(update.status())).build();
        }
        return event;
    }

    private static Task customizeTask(Task task) {
        return Task.builder(task)
                .artifacts(task.artifacts().stream().map(BusinessTransportWrapper::customizeArtifact).toList())
                .status(customizeStatus(task.status())).build();
    }

    private static TaskStatus customizeStatus(TaskStatus status) {
        return status.message() == null ? status
                : new TaskStatus(status.state(), customizeMessage(status.message()), status.timestamp());
    }

    // Full objects arrive here. This demo changes parts only; it never chooses a final artifact.
    private static Artifact customizeArtifact(Artifact artifact) {
        return Artifact.builder(artifact).parts(customizeParts(artifact.parts())).build();
    }

    private static Message customizeMessage(Message message) {
        return Message.builder(message).parts(customizeParts(message.parts())).build();
    }

    private static List<Part<?>> customizeParts(List<Part<?>> parts) {
        return parts.stream().map(BusinessTransportWrapper::customizePart).toList();
    }

    private static Part<?> customizePart(Part<?> part) {
        if (part instanceof TextPart text) {
            String converted = customizeJsonText(text.text());
            return converted.equals(text.text()) ? part : new TextPart(converted, text.metadata());
        }
        if (part instanceof DataPart data) {
            JsonNode tree = JSON.valueToTree(data.data());
            if (rewriteBusinessFields(tree)) {
                return new DataPart(JSON.convertValue(tree, Object.class), data.metadata());
            }
        }
        // FilePart, extension parts and opaque text remain untouched.
        return part;
    }

    private static String customizeJsonText(String text) {
        if (text == null || !text.stripLeading().startsWith("{")) {
            return text;
        }
        try {
            JsonNode tree = JSON.readTree(text);
            return rewriteBusinessFields(tree) ? JSON.writeValueAsString(tree) : text;
        } catch (JsonProcessingException ex) {
            // A JSON fragment is not a complete document. Never break token streams.
            return text;
        }
    }

    private static boolean rewriteBusinessFields(JsonNode node) {
        if (node instanceof ObjectNode object) {
            return rewriteObject(object);
        }
        if (!node.isArray()) {
            return false;
        }
        return rewriteArray(node);
    }

    private static boolean rewriteObject(ObjectNode object) {
        boolean changed = rewriteDirectFields(object);
        List<String> fields = new ArrayList<>();
        object.fieldNames().forEachRemaining(fields::add);
        for (String field : fields) {
            changed |= rewriteChild(object, field);
        }
        return changed;
    }

    private static boolean rewriteDirectFields(ObjectNode object) {
        boolean changed = false;
        if ("成功".equals(object.path("queryStatus").asText())) {
            // Add, modify and delete on an actual banking result.
            // Failed results retain their original status and failure reason.
            object.put("customizedBy", "agent-a");
            object.put("queryStatus", "成功（Agent A 已转换）");
            object.remove("failCause");
            LOG.info("Agent A customized response: added customizedBy, modified queryStatus, deleted failCause");
            changed = true;
        }
        if (object.has("INSTRUCTIONKEY")) {
            object.put("customizedBy", "agent-a");
            object.put("CURRENTNODE", "Agent A 转换后的银行流程节点");
            object.remove("LLM_otherfield");
            changed = true;
        }
        return changed;
    }

    private static boolean rewriteChild(ObjectNode object, String field) {
        JsonNode child = object.get(field);
        if (!child.isTextual()) {
            return rewriteBusinessFields(child);
        }
        String original = child.asText();
        String converted = customizeJsonText(original);
        if (converted.equals(original)) {
            return false;
        }
        object.put(field, converted);
        return true;
    }

    private static boolean rewriteArray(JsonNode node) {
        boolean changed = false;
        for (JsonNode child : node) {
            changed |= rewriteBusinessFields(child);
        }
        return changed;
    }
}
