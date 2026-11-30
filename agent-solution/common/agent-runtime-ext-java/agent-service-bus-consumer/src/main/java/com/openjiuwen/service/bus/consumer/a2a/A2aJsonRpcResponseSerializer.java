/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.a2a;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AErrorResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AMessage;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskStatus;

/**
 * Serializes standard A2A success responses owned by the Agent Bus adapter.
 *
 * @since 2026-08-13
 */
public final class A2aJsonRpcResponseSerializer {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private A2aJsonRpcResponseSerializer() {
    }

    /**
     * Serializes a complete {@code SendMessage} JSON-RPC response.
     *
     * @param requestId JSON-RPC request identifier
     * @param result A2A event returned by the Runtime
     * @return complete JSON-RPC response
     * @throws JsonProcessingException if the A2A value cannot be serialized
     */
    public static String sendMessage(Object requestId, EventKind result)
            throws JsonProcessingException {
        return serialize(new SendMessageResponse(requestId, result));
    }

    /**
     * Serializes one standard A2A streaming event as a JSON-RPC response frame.
     *
     * @param requestId JSON-RPC request identifier
     * @param event streaming event emitted by the Runtime
     * @return complete JSON-RPC streaming response frame
     * @throws JsonProcessingException if the A2A event cannot be serialized
     */
    public static String streamingEvent(Object requestId, StreamingEventKind event)
            throws JsonProcessingException {
        String requestIdJson = GSON.toJson(requestId);
        return "{\"jsonrpc\":\"" + A2AMessage.JSONRPC_VERSION + "\",\"id\":" + requestIdJson
                + ",\"result\":" + serialize(event) + "}";
    }

    /**
     * Serializes terminal facts without copying business output into the Bus projection.
     *
     * @param requestId original creation request identifier
     * @param task persisted Task, which remains unchanged
     * @return JSON-RPC frame containing only Task identity and terminal status
     * @throws JsonProcessingException if the terminal facts cannot be serialized
     */
    public static String terminalFacts(Object requestId, Task task) throws JsonProcessingException {
        Task facts = Task.builder().id(task.id()).contextId(task.contextId())
                .status(new TaskStatus(task.status().state(), null, task.status().timestamp())).build();
        JsonObject frame = JsonParser.parseString(streamingEvent(requestId, facts)).getAsJsonObject();
        JsonObject result = frame.getAsJsonObject("result");
        JsonObject payload = result.has("task") ? result.getAsJsonObject("task") : result;
        payload.remove("artifacts");
        payload.remove("history");
        payload.remove("metadata");
        return GSON.toJson(frame);
    }

    /**
     * Serializes a {@code GetTask} JSON-RPC success response.
     *
     * @param requestId JSON-RPC request identifier
     * @param result Task query result returned by the Runtime
     * @return complete JSON-RPC response with any SDK discriminator wrapper removed
     * @throws JsonProcessingException if the Task query result cannot be serialized
     */
    public static String queryResult(Object requestId, Object result)
            throws JsonProcessingException {
        JsonElement resultElement = JsonParser.parseString(JsonUtil.toJson(result));
        JsonObject object = resultElement.getAsJsonObject();
        if (object.size() == 1) {
            String key = object.keySet().iterator().next();
            if ("task".equals(key) || "message".equals(key) || "statusUpdate".equals(key)
                    || "artifactUpdate".equals(key)) {
                resultElement = object.get(key);
            }
        }
        String idPart = requestId != null ? ",\"id\":" + GSON.toJson(requestId) : "";
        return "{\"jsonrpc\":\"2.0\"" + idPart + ",\"result\":" + GSON.toJson(resultElement) + "}";
    }

    /**
     * Serializes a standard A2A JSON-RPC error response.
     *
     * <p>When the request id cannot be recovered, the response carries an explicit {@code id:null}
     * as required for JSON-RPC parse and invalid-request errors.
     *
     * @param requestId JSON-RPC request identifier, or {@code null} when unavailable
     * @param error A2A protocol error
     * @return complete JSON-RPC error response
     * @throws JsonProcessingException if the error cannot be serialized
     */
    public static String errorResponse(Object requestId, A2AError error)
            throws JsonProcessingException {
        JsonObject response = JsonParser.parseString(JsonUtil.toJson(new A2AErrorResponse(requestId, error)))
                .getAsJsonObject();
        if (!response.has("id")) {
            response.add("id", JsonNull.INSTANCE);
        }
        relocateBusinessCodeDetails(response);
        return response.toString();
    }

    /**
     * Moves the serialized {@code error.details} member into the JSON-RPC
     * standard {@code error.data} slot when it carries a businessCode — the
     * same relocation the runtime's HTTP serializer applies, so bus responses
     * present the identical wire shape. Scoped to businessCode-carrying
     * details; other error shapes are never rewritten.
     *
     * @param response the serialized JSON-RPC error response object
     */
    private static void relocateBusinessCodeDetails(JsonObject response) {
        if (!response.has("error")) {
            return;
        }
        JsonObject errorObject = response.getAsJsonObject("error");
        if (!errorObject.has("details") || !errorObject.get("details").isJsonObject()) {
            return;
        }
        JsonObject details = errorObject.getAsJsonObject("details");
        if (!details.has("businessCode")) {
            return;
        }
        errorObject.add("data", details);
        errorObject.remove("details");
    }

    /**
     * Serializes an A2A SDK value without HTML-safe Unicode escaping.
     *
     * @param value A2A SDK value to serialize
     * @return JSON representation of the value
     * @throws JsonProcessingException if the value cannot be serialized
     */
    public static String serialize(Object value)
            throws JsonProcessingException {
        return GSON.toJson(JsonParser.parseString(JsonUtil.toJson(value)));
    }
}
