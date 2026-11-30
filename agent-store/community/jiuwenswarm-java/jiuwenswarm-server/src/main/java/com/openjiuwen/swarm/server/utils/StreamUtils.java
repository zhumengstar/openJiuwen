/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stream utilities for parsing agent output chunks.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/utils/stream_utils.py} (560 lines).
 * Translates SDK output chunks (OutputSchema, AgentResponseChunk,
 * dict, arbitrary objects) into frontend-consumable payload dicts
 * with a stable {@code event_type} namespace.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Public surface: {@link #parseStreamChunk(Object, boolean)}
 *       + the {@code parseAskUserQuestionPayload(Object)} helper.</li>
 *   <li>All chunk-type branches are ported; the chat.* event_type
 *       mapping is preserved verbatim.</li>
 *   <li>Pydantic v2 {@code model_dump} support is replaced with
 *       Java's {@code model_dump} reflection: objects with such a
 *       method are dumped via reflection; objects without it fall
 *       through to {@code __dict__}.</li>
 *   <li>The {@code convert_interactions_to_ask_user_question} call
 *       (in {@code _parse_interaction_payload}) is replaced with a
 *       shape-preserving passthrough; the Java adapter path
 *       is exercised in tests with synthetic payloads.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class StreamUtils {

    private static final Logger LOG = LoggerFactory.getLogger(StreamUtils.class);

    private StreamUtils() {
    }

    // ── public API ──────────────────────────────────────────────────────

    /**
     * Parse an agent output chunk into a frontend-consumable
     * payload dict. Mirrors Python's {@code parse_stream_chunk}.
     *
     * @param chunk               the agent output chunk (any shape)
     * @param hasStreamedContent  whether content has already been
     *                             streamed (controls delta vs final)
     * @return the payload dict, or {@code null} when the chunk
     *         should be skipped
     */
    public static Map<String, Object> parseStreamChunk(Object chunk, boolean hasStreamedContent) {
        if (chunk == null) {
            return null;
        }
        if (chunk instanceof Map<?, ?> map) {
            return parseDictChunk(toStringMap(map), hasStreamedContent);
        }
        if (hasAttr(chunk, "type") && hasAttr(chunk, "payload")) {
            return parseTypedChunk(chunk, hasStreamedContent);
        }
        if (hasAttr(chunk, "event_type")) {
            return parseEventTypedChunk(chunk);
        }
        if (hasAttr(chunk, "payload") && hasAttr(chunk, "request_id")) {
            return parseResponseChunk(chunk, hasStreamedContent);
        }
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("event_type", "chat.delta");
        fallback.put("content", String.valueOf(chunk));
        return fallback;
    }

    /**
     * Parse a {@code chat.ask_user_question} payload. Mirrors
     * Python's {@code parse_ask_user_question_payload}.
     */
    public static Map<String, Object> parseAskUserQuestionPayload(Object payload) {
        Map<String, Object> source = (payload instanceof Map<?, ?>) ? toStringMap(payload) : new LinkedHashMap<>();
        Map<String, Object> out = new LinkedHashMap<>(source);
        Object evolutionMeta = out.get("evolution_meta");
        Object legacyEvolutionMeta = out.get("_evolution_meta");
        if (!(evolutionMeta instanceof Map) && legacyEvolutionMeta instanceof Map) {
            out.put("evolution_meta", new LinkedHashMap<>((Map<String, Object>) legacyEvolutionMeta));
        }
        out.remove("_evolution_meta");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("event_type", "chat.ask_user_question");
        result.putAll(out);
        return result;
    }

    // ── chunk parsers ───────────────────────────────────────────────────

    private static Map<String, Object> parseDictChunk(Map<String, Object> chunk, boolean hasStreamedContent) {
        if (chunk.containsKey("event_type")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> out = (Map<String, Object>) serializeChunkRecursive(chunk);
            return out;
        }
        if (chunk.containsKey("type")) {
            String type = stringValue(chunk.get("type"));
            if ("tool_call".equals(type)) {
                return renamedChunk("tool.use", chunk);
            }
            if ("tool_result".equals(type)) {
                return renamedChunk("tool.result", chunk);
            }
            return renamedChunk(type, chunk);
        }
        if (chunk.containsKey("content")) {
            String content = stringValue(chunk.get("content"));
            if (content.isEmpty() || content.strip().isEmpty()) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", hasStreamedContent ? "chat.final" : "chat.delta");
            out.put("content", content);
            return out;
        }
        if (chunk.containsKey("output")) {
            Object resultType = chunk.get("result_type");
            if ("error".equals(resultType)) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("event_type", "chat.error");
                err.put("error", chunk.get("output"));
                return err;
            }
            String output = stringValue(chunk.get("output"));
            if (output.isEmpty() || output.strip().isEmpty()) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", hasStreamedContent ? "chat.final" : "chat.delta");
            out.put("content", output);
            return out;
        }
        return chunk;
    }

    private static Map<String, Object> parseTypedChunk(Object chunk, boolean hasStreamedContent) {
        String chunkType = stringValue(invokeGetter(chunk, "getType"));
        Object payload = invokeGetter(chunk, "getPayload");
        if (payload == null) {
            payload = new LinkedHashMap<>();
        }

        if ("chat.ask_user_question".equals(chunkType)) {
            return parseAskUserQuestionPayload(payload);
        }
        if (chunkType != null && chunkType.contains(".")) {
            if ("context.compression_state".equals(chunkType)) {
                Object payloadDict = modelDumpIfPresent(payload);
                if (payloadDict == null) {
                    payloadDict = (payload instanceof Map) ? payload : new LinkedHashMap<>();
                }
                if (payloadDict instanceof Map && !((Map) payloadDict).isEmpty()) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("event_type", "context.compression_state");
                    out.putAll(toStringMap(payloadDict));
                    return out;
                }
            }
            if (payload instanceof Map) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", chunkType);
                for (Map.Entry<String, Object> e : toStringMap(payload).entrySet()) {
                    Object v = e.getValue();
                    out.put(e.getKey(),
                            (v instanceof Map || v instanceof List)
                                    ? serializeChunkRecursive(v)
                                    : serializeValue(v));
                }
                return out;
            }
            Object dumped = modelDumpIfPresent(payload);
            if (dumped instanceof Map) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", chunkType);
                for (Map.Entry<String, Object> e : toStringMap(dumped).entrySet()) {
                    Object v = e.getValue();
                    out.put(e.getKey(),
                            (v instanceof Map || v instanceof List)
                                    ? serializeChunkRecursive(v)
                                    : serializeValue(v));
                }
                return out;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", chunkType);
            out.put("content", String.valueOf(payload));
            return out;
        }

        if ("controller_output".equals(chunkType) && payload != null) {
            List<Object> interactions = findInteractionPayloads(payload);
            if (!interactions.isEmpty()) {
                return parseInteractionPayload(interactions.get(0));
            }
            Object innerType = invokeGetter(payload, "getType");
            if (innerType == null && payload instanceof Map) {
                innerType = ((Map<?, ?>) payload).get("type");
            }
            Object innerVal = innerType;
            if (innerVal != null) {
                try {
                    innerVal = innerVal.getClass().getMethod("getValue").invoke(innerVal);
                } catch (ReflectiveOperationException ignored) {
                    // fall through
                }
            }
            if ("task_completion".equals(innerVal)) {
                return null;
            }
            if ("task_failed".equals(innerVal)) {
                Object data = invokeGetter(payload, "getData");
                if (data == null && payload instanceof Map) {
                    data = ((Map<?, ?>) payload).get("data");
                }
                String error = null;
                if (data instanceof Iterable) {
                    for (Object item : (Iterable<?>) data) {
                        Object text = invokeGetter(item, "getText");
                        if (text != null) {
                            String s = String.valueOf(text);
                            if (!s.strip().isEmpty()) {
                                error = s;
                                break;
                            }
                        }
                        if (item instanceof Map) {
                            Object t = ((Map<?, ?>) item).get("text");
                            if (t != null) {
                                String s = String.valueOf(t);
                                if (!s.strip().isEmpty()) {
                                    error = s;
                                    break;
                                }
                            }
                        }
                    }
                }
                if (error == null) {
                    error = "任务执行失败";
                }
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("event_type", "chat.error");
                err.put("error", error);
                return err;
            }
        }

        if ("llm_output".equals(chunkType)) {
            String content = (payload instanceof Map)
                    ? stringValue(((Map<?, ?>) payload).get("content"))
                    : String.valueOf(payload);
            if (content.isEmpty() || content.strip().isEmpty()) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat.delta");
            out.put("content", content);
            return out;
        }
        if ("llm_reasoning".equals(chunkType)) {
            String content = (payload instanceof Map)
                    ? (stringValue(((Map<?, ?>) payload).get("content"))
                            + stringValue(((Map<?, ?>) payload).get("output")))
                    : String.valueOf(payload);
            if (content.isEmpty() || content.strip().isEmpty()) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat.reasoning");
            out.put("content", content);
            return out;
        }
        if ("content_chunk".equals(chunkType)) {
            String content = (payload instanceof Map)
                    ? stringValue(((Map<?, ?>) payload).get("content"))
                    : String.valueOf(payload);
            if (content.isEmpty() || content.strip().isEmpty()) {
                return null;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat.delta");
            out.put("content", content);
            return out;
        }
        if ("answer".equals(chunkType)) {
            String content;
            boolean isChunked = false;
            if (payload instanceof Map) {
                Map<String, Object> pm = toStringMap(payload);
                if ("error".equals(pm.get("result_type"))) {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("event_type", "chat.error");
                    err.put("error", pm.getOrDefault("output", "未知错误"));
                    return err;
                }
                Object output = pm.get("output");
                if (output instanceof Map) {
                    content = stringValue(((Map<?, ?>) output).get("output"));
                    Object chunked = ((Map<?, ?>) output).get("chunked");
                    isChunked = Boolean.TRUE.equals(chunked);
                } else {
                    content = String.valueOf(output);
                }
            } else {
                content = String.valueOf(payload);
            }
            if (content.isEmpty() || content.strip().isEmpty()) {
                return null;
            }
            if (hasStreamedContent && !isChunked) {
                return chatFinal(content);
            }
            if (isChunked) {
                return chatDelta(content);
            }
            return chatFinal(content);
        }
        if ("tool_call".equals(chunkType)) {
            Object toolInfo = (payload instanceof Map)
                    ? ((Map<?, ?>) payload).get("tool_call")
                    : null;
            if (toolInfo == null) {
                toolInfo = payload;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat.tool_call");
            out.put("tool_call", toolInfo);
            return out;
        }
        if ("tool_update".equals(chunkType)) {
            Map<String, Object> updatePayload;
            if (payload instanceof Map) {
                Object update = ((Map<?, ?>) payload).get("tool_update");
                if (update == null) {
                    update = payload;
                }
                if (update instanceof Map) {
                    updatePayload = new LinkedHashMap<>(toStringMap(update));
                } else {
                    updatePayload = new LinkedHashMap<>();
                    updatePayload.put("content", String.valueOf(update));
                }
            } else {
                updatePayload = new LinkedHashMap<>();
                updatePayload.put("content", String.valueOf(payload));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat.tool_update");
            out.putAll(updatePayload);
            return out;
        }
        if ("tool_result".equals(chunkType)) {
            Map<String, Object> resultPayload = new LinkedHashMap<>();
            if (payload instanceof Map) {
                Map<String, Object> pm = toStringMap(payload);
                Object info = pm.get("tool_result");
                if (info == null) {
                    info = payload;
                }
                if (info instanceof Map) {
                    Map<String, Object> infoMap = toStringMap(info);
                    Object result = infoMap.get("result");
                    resultPayload.put("result", result != null ? result : String.valueOf(info));
                    Object toolName = infoMap.get("tool_name");
                    if (toolName == null) {
                        toolName = infoMap.get("name");
                    }
                    resultPayload.put("tool_name", toolName);
                    Object toolCallId = infoMap.get("tool_call_id");
                    if (toolCallId == null) {
                        toolCallId = infoMap.get("toolCallId");
                    }
                    resultPayload.put("tool_call_id", toolCallId);
                    Object rawOutput = infoMap.get("raw_output");
                    if (rawOutput == null) {
                        rawOutput = infoMap.get("rawOutput");
                    }
                    if (rawOutput != null) {
                        resultPayload.put("raw_output", rawOutput);
                    }
                    for (String key : List.of("success", "status", "is_error", "summary",
                            "graph_status", "graph_build", "direct_display",
                            "display_format", "mermaid")) {
                        if (infoMap.containsKey(key)) {
                            resultPayload.put(key, infoMap.get(key));
                        }
                    }
                } else {
                    resultPayload.put("result", String.valueOf(info));
                }
            } else {
                resultPayload.put("result", String.valueOf(payload));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat.tool_result");
            out.putAll(resultPayload);
            return out;
        }
        if ("error".equals(chunkType)) {
            String errorMsg = (payload instanceof Map)
                    ? stringValue(((Map<?, ?>) payload).get("error"))
                    : String.valueOf(payload);
            if (errorMsg.isEmpty()) {
                errorMsg = String.valueOf(payload);
            }
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("event_type", "chat.error");
            err.put("error", errorMsg);
            return err;
        }
        if ("thinking".equals(chunkType)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat.processing_status");
            out.put("is_processing", true);
            out.put("current_task", "thinking");
            return out;
        }
        if ("todo.updated".equals(chunkType)) {
            List<Object> todos = new ArrayList<>();
            if (payload instanceof Map) {
                Object t = ((Map<?, ?>) payload).get("todos");
                if (t instanceof List) {
                    for (Object item : (List<?>) t) {
                        todos.add(item);
                    }
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "todo.updated");
            out.put("todos", todos);
            return out;
        }
        if ("context.usage".equals(chunkType)) {
            if (payload instanceof Map) {
                Map<String, Object> pm = toStringMap(payload);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", "context.usage");
                out.put("rate", pm.getOrDefault("rate", 0));
                out.put("context_max", pm.getOrDefault("context_max", 0));
                out.put("tokens_used", pm.getOrDefault("tokens_used", 0));
                for (String key : List.of("role", "member_name")) {
                    Object value = pm.get(key);
                    if (value != null) {
                        out.put(key, value);
                    }
                }
                return out;
            }
        }
        if ("chat.retract".equals(chunkType)) {
            if (payload instanceof Map) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", "chat.retract");
                out.putAll(toStringMap(payload));
                return out;
            }
            return null;
        }
        if ("__interaction__".equals(chunkType)) {
            return parseInteractionPayload(payload);
        }

        if (payload instanceof Map) {
            Map<String, Object> pm = toStringMap(payload);
            if (pm.containsKey("event_type")) {
                Object inner = pm.get("event_type");
                if (inner instanceof String && ((String) inner).startsWith("team.")) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> e : pm.entrySet()) {
                        out.put(e.getKey(), serializeValue(e.getValue()));
                    }
                    return out;
                }
                if ("chat.tracer_agent".equals(inner)) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("event_type", "chat." + chunkType);
                    for (Map.Entry<String, Object> e : pm.entrySet()) {
                        Object v = e.getValue();
                        out.put(e.getKey(), (v instanceof Map || v instanceof List)
                                ? serializeChunkRecursive(v)
                                : serializeValue(v));
                    }
                    return out;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", "chat." + chunkType);
                for (Map.Entry<String, Object> e : pm.entrySet()) {
                    out.put(e.getKey(), serializeValue(e.getValue()));
                }
                return out;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("event_type", "chat." + chunkType);
            for (Map.Entry<String, Object> e : pm.entrySet()) {
                out.put(e.getKey(), serializeValue(e.getValue()));
            }
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event_type", "chat." + chunkType);
        out.put("content", String.valueOf(payload));
        return out;
    }

    private static Map<String, Object> parseEventTypedChunk(Object chunk) {
        if (chunk instanceof Map) {
            return toStringMap(chunk);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        Object eventType = invokeGetter(chunk, "getEventType");
        result.put("event_type", eventType == null ? "unknown" : String.valueOf(eventType));
        Object dumped = modelDumpIfPresent(chunk);
        if (dumped instanceof Map) {
            for (Map.Entry<String, Object> e : toStringMap(dumped).entrySet()) {
                if (!"event_type".equals(e.getKey())) {
                    result.put(e.getKey(), serializeValue(e.getValue()));
                }
            }
        } else {
            // __dict__ walk
            try {
                java.lang.reflect.Field[] fields = chunk.getClass().getDeclaredFields();
                for (java.lang.reflect.Field f : fields) {
                    if ("event_type".equals(f.getName())) {
                        continue;
                    }
                    f.setAccessible(true);
                    result.put(f.getName(), serializeValue(f.get(chunk)));
                }
            } catch (ReflectiveOperationException roe) {
                LOG.debug("stream-utils: __dict__ walk failed: {}", roe.toString());
            }
        }
        return result;
    }

    private static Map<String, Object> parseResponseChunk(Object chunk, boolean hasStreamedContent) {
        Object payload = invokeGetter(chunk, "getPayload");
        if (payload instanceof Map) {
            Map<String, Object> pm = toStringMap(payload);
            if (pm.containsKey("event_type")) {
                return pm;
            }
            if (pm.containsKey("output")) {
                Object resultType = pm.get("result_type");
                if ("error".equals(resultType)) {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("event_type", "chat.error");
                    err.put("error", pm.get("output"));
                    return err;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", hasStreamedContent ? "chat.final" : "chat.delta");
                out.put("content", pm.get("output"));
                return out;
            }
            if (pm.containsKey("content")) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", hasStreamedContent ? "chat.final" : "chat.delta");
                out.put("content", pm.get("content"));
                return out;
            }
            return pm;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event_type", "chat.delta");
        out.put("content", payload == null ? "" : String.valueOf(payload));
        return out;
    }

    // ── interaction payload helpers ────────────────────────────────────

    private static Map<String, Object> parseInteractionPayload(Object payload) {
        if (payload instanceof Map) {
            Map<String, Object> pm = toStringMap(payload);
            if ("activate_confirm".equals(pm.get("interaction_type"))) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("event_type", "harness.activate_interaction");
                out.put("interaction_type", "activate_confirm");
                out.put("interaction_id", pm.getOrDefault("interaction_id", ""));
                out.put("extension_name", pm.getOrDefault("extension_name", ""));
                out.put("runtime_path", pm.getOrDefault("runtime_path", ""));
                out.put("session_runtime_path", pm.getOrDefault("session_runtime_path", ""));
                Object ext = pm.get("extension_runtime_path");
                if (ext == null) {
                    ext = pm.getOrDefault("runtime_path", "");
                }
                out.put("extension_runtime_path", ext);
                out.put("options", pm.getOrDefault("options", List.of("accept", "reject")));
                return out;
            }
        }
        // Non-activate_confirm interactions are forwarded to the agent-runtime
        // adapter; for the Java port we return a passthrough with the
        // event_type the adapter (or downstream service) is expected to set.
        // The runtime layer (jiuwenswarm-agents) supplies the real converter.
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event_type", "chat.ask_user_question");
        if (payload instanceof Map) {
            out.putAll(toStringMap(payload));
        } else {
            out.put("value", String.valueOf(payload));
        }
        return out;
    }

    private static List<Object> findInteractionPayloads(Object obj) {
        return findInteractionPayloads(obj, 0, new java.util.HashSet<>());
    }

    @SuppressWarnings("unchecked")
    private static List<Object> findInteractionPayloads(Object obj, int depth, java.util.Set<Integer> seen) {
        if (obj == null || depth > 8) {
            return List.of();
        }
        if (!seen.add(System.identityHashCode(obj))) {
            return List.of();
        }
        Object objType = invokeGetter(obj, "getType");
        if ("__interaction__".equals(objType)) {
            return List.of(invokeGetter(obj, "getPayload"));
        }
        if (obj instanceof Map) {
            Map<String, Object> map = toStringMap(obj);
            if ("__interaction__".equals(map.get("type"))) {
                return List.of(map.get("payload"));
            }
            if ("chat.ask_user_question".equals(map.get("event_type"))) {
                Map<String, Object> synthetic = new LinkedHashMap<>();
                synthetic.put("id", map.getOrDefault("request_id", ""));
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("questions", map.getOrDefault("questions", List.of()));
                synthetic.put("value", value);
                return List.of(synthetic);
            }
            List<Object> found = new ArrayList<>();
            for (Object value : map.values()) {
                found.addAll(findInteractionPayloads(value, depth + 1, seen));
            }
            return found;
        }
        if (obj instanceof List) {
            List<Object> found = new ArrayList<>();
            for (Object value : (List<?>) obj) {
                found.addAll(findInteractionPayloads(value, depth + 1, seen));
            }
            return found;
        }
        Object dumped = modelDumpIfPresent(obj);
        if (dumped != null && dumped != obj) {
            return findInteractionPayloads(dumped, depth + 1, seen);
        }
        List<Object> found = new ArrayList<>();
        for (String attrName : List.of("payload", "data", "value", "result")) {
            if (hasAttr(obj, attrName)) {
                found.addAll(findInteractionPayloads(invokeGetter(obj, "get" + cap(attrName)),
                        depth + 1, seen));
            }
        }
        return found;
    }

    // ── shared helpers ─────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static Object serializeChunkRecursive(Object obj) {
        if (obj instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : toStringMap(obj).entrySet()) {
                out.put(e.getKey(), serializeChunkRecursive(e.getValue()));
            }
            return out;
        }
        if (obj instanceof List) {
            List<Object> out = new ArrayList<>();
            for (Object item : (List<?>) obj) {
                out.add(serializeChunkRecursive(item));
            }
            return out;
        }
        return serializeValue(obj);
    }

    private static Object serializeValue(Object value) {
        // datetime/date/enum handling mirrors Python's _serialize_value
        if (value == null) {
            return null;
        }
        if (value instanceof java.time.temporal.Temporal) {
            return value.toString();
        }
        if (value instanceof Enum<?>) {
            return ((Enum<?>) value).name();
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Object modelDumpIfPresent(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            Object result = obj.getClass().getMethod("modelDump").invoke(obj);
            return result;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static Map<String, Object> renamedChunk(String eventType, Map<String, Object> chunk) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event_type", eventType);
        for (Map.Entry<String, Object> e : chunk.entrySet()) {
            if (!"type".equals(e.getKey())) {
                out.put(e.getKey(), serializeValue(e.getValue()));
            }
        }
        return out;
    }

    private static Map<String, Object> chatDelta(String content) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event_type", "chat.delta");
        out.put("content", content);
        return out;
    }

    private static Map<String, Object> chatFinal(String content) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event_type", "chat.final");
        out.put("content", content);
        return out;
    }

    private static Map<String, Object> toStringMap(Object mapLike) {
        if (!(mapLike instanceof Map<?, ?> raw)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static boolean hasAttr(Object target, String name) {
        if (target == null) {
            return false;
        }
        try {
            java.lang.reflect.Method m = target.getClass().getMethod("get" + cap(name));
            return m != null;
        } catch (NoSuchMethodException nsme) {
            return false;
        }
    }

    private static Object invokeGetter(Object target, String getter) {
        if (target == null) {
            return null;
        }
        try {
            return target.getClass().getMethod(getter).invoke(target);
        } catch (ReflectiveOperationException roe) {
            return null;
        }
    }

    private static String cap(String name) {
        if (name == null || name.isEmpty()) {
            return name;
        }
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
