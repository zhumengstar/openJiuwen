/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Converts a host-specific REST protocol to and from the runtime A2A contract.
 *
 * @since 0.1.0
 */
public interface CustomRestProtocolAdapter {
    /**
     * Converts the host request into an A2A send command.
     *
     * @param context immutable host request context
     * @return A2A send command
     */
    A2ASendCommand toA2ARequest(Context context);

    /**
     * Projects an A2A Task to the customer response. The task context id is the business conversation id
     * supplied in {@link MessageSendParams#message()}.
     *
     * @param task A2A task returned by the runtime
     * @param context immutable host request context
     * @return host-specific response
     */
    Object fromA2ATask(Task task, Context context);

    /**
     * Projects a streaming event to the customer response. Event context ids preserve the business conversation id
     * supplied in {@link MessageSendParams#message()}.
     *
     * @param event A2A streaming event
     * @param context immutable host request context
     * @return host-specific SSE event
     */
    SseEvent fromA2AStreamEvent(StreamingEventKind event, Context context);

    /**
     * Projects a request failure to the host response format.
     *
     * @param error stable Custom REST error
     * @param context immutable host request context
     * @return host-specific error response
     */
    Object fromError(CustomRestError error, Context context);

    /**
     * Projects a streaming failure to the host SSE format.
     *
     * @param error stable Custom REST error
     * @param context immutable host request context
     * @return host-specific SSE error event
     */
    SseEvent fromStreamError(CustomRestError error, Context context);

    /**
     * A Custom REST request mapped to the runtime A2A contract.
     *
     * @param params A2A message parameters
     * @param stream whether to execute through the streaming request handler
     */
    record A2ASendCommand(MessageSendParams params, boolean stream) {
        /**
         * Creates a command from the legacy contract where the conversation id was a separate argument.
         *
         * @param params A2A message parameters
         * @param conversationId business conversation id to store in the A2A message
         * @param stream whether to execute through the streaming request handler
         * @deprecated set {@link Message#contextId()} in {@code params} and use
         *             {@link #A2ASendCommand(MessageSendParams, boolean)}
         */
        @Deprecated
        public A2ASendCommand(MessageSendParams params, String conversationId, boolean stream) {
            this(withConversationId(params, conversationId), stream);
        }

        private static MessageSendParams withConversationId(MessageSendParams params, String conversationId) {
            if (params == null || Objects.equals(params.message().contextId(), conversationId)) {
                return params;
            }
            Message message = Message.builder(params.message()).contextId(conversationId).build();
            return new MessageSendParams(message, params.configuration(), params.metadata(), params.tenant());
        }
    }

    record SseEvent(String event, Object data) {
    }

    /**
     * A file carried by a multipart/form-data request, as parsed by the framework dispatch layer.
     * The bytes are raw (not base64-encoded); host adapters encode them when mapping to
     * {@code FileWithBytes} so the framework never holds the ~1.33x inflated copy.
     *
     * @param fieldName multipart form field name (hosts may distinguish business files by field)
     * @param filename original client-side file name
     * @param contentType declared part content type
     * @param bytes raw file content
     * @since 0.1.0
     */
    record UploadedFile(String fieldName, String filename, String contentType, byte[] bytes) {
    }

    record Context(Map<String, List<String>> headers, Map<String, String> pathVariables,
            Map<String, List<String>> queryParams, Map<String, Object> body, List<UploadedFile> files) {
        public Context {
            headers = immutableMultiMap(headers);
            pathVariables = pathVariables == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(pathVariables));
            queryParams = immutableMultiMap(queryParams);
            body = body == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(body));
            // Non-multipart requests always yield an empty list so hosts can iterate safely.
            files = files == null ? List.of() : List.copyOf(files);
        }

        /**
         * Creates a context without uploaded files, matching the pre-multipart contract.
         *
         * @param headers immutable request headers
         * @param pathVariables immutable path variables
         * @param queryParams immutable query parameters
         * @param body immutable parsed request body
         * @deprecated use {@link #Context(Map, Map, Map, Map, List)}; multipart files default to empty
         */
        @Deprecated
        public Context(Map<String, List<String>> headers, Map<String, String> pathVariables,
                Map<String, List<String>> queryParams, Map<String, Object> body) {
            this(headers, pathVariables, queryParams, body, List.of());
        }

        private static Map<String, List<String>> immutableMultiMap(Map<String, List<String>> source) {
            if (source == null || source.isEmpty()) {
                return Map.of();
            }
            Map<String, List<String>> copy = new LinkedHashMap<>();
            source.forEach((key, values) -> copy.put(key, values == null ? List.of() : List.copyOf(values)));
            return Collections.unmodifiableMap(copy);
        }
    }

    /**
     * A stable Custom REST error projected to the host format.
     *
     * @param httpStatus stable HTTP status
     * @param code stable error code
     * @param message human-readable error message
     * @param businessCode optional runtime overload classification
     *            ({@code null} when the failure carries none)
     * @since 0.1.4 the record grew the {@code businessCode} component
     */
    record CustomRestError(int httpStatus, String code, String message, String businessCode) {

        /**
         * Creates an error without a business code, matching the
         * pre-business-code contract.
         *
         * @param httpStatus stable HTTP status
         * @param code stable error code
         * @param message human-readable error message
         */
        public CustomRestError(int httpStatus, String code, String message) {
            this(httpStatus, code, message, null);
        }
    }
}
