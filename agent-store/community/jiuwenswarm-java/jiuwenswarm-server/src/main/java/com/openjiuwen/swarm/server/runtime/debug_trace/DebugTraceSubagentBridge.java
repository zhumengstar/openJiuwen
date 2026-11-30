/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Capture a subagent's stream into the active run's debug dump.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/debug_trace/subagent_capture.py}
 * and the registration shape of
 * {@code task_tool_patch.py}.
 *
 * <h2>Translation status (adapted-java)</h2>
 * <p>Java has no Python-style runtime monkey-patch. The original
 * Python {@code apply_task_tool_debug_patch} rewrites the SDK's
 * {@code TaskTool.invoke} at module import time. The Java port
 * preserves the <em>observable behaviour</em> (a subagent's stream
 * is fed into the active {@link DebugStreamLogger} when a debug
 * run is active) but exposes it as:
 *
 * <ul>
 *   <li>{@link #invokeSubagentWithTrace(Subagent, SubagentInvocation, String)} —
 *       runs a subagent's stream, feeds every chunk to the active
 *       logger, and reduces the chunks back into an invoke-style
 *       result.</li>
 *   <li>{@link #registerTaskToolBridge(TaskToolInvoker)} — a
 *       register-once call. The runtime layer (jiuwenswarm-agents or
 *       a future agent-core extension) wires the invoker into its
 *       {@code TaskTool} implementation; when the invoker sees a
 *       debug run it routes through this bridge, otherwise it
 *       short-circuits to the pristine SDK path with zero
 *       regression. The Python module-level
 *       {@code apply_task_tool_debug_patch()} becomes the
 *       default no-op + a flag setter here.</li>
 * </ul>
 *
 * <p>The Java adapter contract is the {@link Subagent} functional
 * interface (mirrors the SDK's {@code DeepAgent} shape: {@code invoke}
 * and {@code stream}) plus the {@link StreamChunk} record (mirrors
 * the SDK's {@code (type, payload)} chunk envelope).
 *
 * @since 0.2.5
 */
public final class DebugTraceSubagentBridge {

    private static final Logger LOG = LoggerFactory.getLogger(DebugTraceSubagentBridge.class);

    private static final AtomicBoolean PATCH_REGISTERED = new AtomicBoolean(false);
    private static volatile TaskToolInvoker TASK_TOOL_INVOKER;

    private DebugTraceSubagentBridge() {
    }

    /**
     * Subagent contract: mirrors the SDK's {@code DeepAgent} surface
     * that the Python original calls into. Functional interface so
     * the runtime layer can supply a small adapter without dragging
     * the SDK's full type into the server module.
     */
    public interface Subagent {
        /**
         * Stream chunks; the consumer iterates them lazily. Mirrors
         * the SDK's {@code stream(inputs, session=...)} async
         * generator.
         */
        Iterable<StreamChunk> stream(Map<String, Object> inputs, Object session);

        /**
         * Invoke (no streaming); the SDK's plain path. Mirrors the
         * SDK's {@code invoke(inputs, session=...)} coroutine.
         */
        Map<String, Object> invoke(Map<String, Object> inputs, Object session);
    }

    /**
     * Single stream chunk. Mirrors the SDK's
     * {@code (type, payload)} envelope. The Python code uses
     * {@code getattr(chunk, "type", None)} then
     * {@code getattr(chunk, "payload", None)}; this record
     * captures the same two fields and is built from a Map shape
     * (e.g. {@code {"type": "llm_output", "payload": {...}}}) or
     * from a SDK chunk object.
     */
    public record StreamChunk(String type, Map<String, Object> payload) {
        public static StreamChunk of(String type, Map<String, Object> payload) {
            return new StreamChunk(type, payload);
        }

        public static StreamChunk fromObject(Object raw) {
            if (raw == null) {
                return new StreamChunk(null, Map.of());
            }
            if (raw instanceof StreamChunk sc) {
                return sc;
            }
            if (raw instanceof Map<?, ?> m) {
                Object t = m.get("type");
                if (t == null) {
                    t = m.get("event_type");
                }
                Object p = m.get("payload");
                if (p == null) {
                    p = m.get("data");
                }
                Map<String, Object> payloadMap;
                if (p instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cast = (Map<String, Object>) p;
                    payloadMap = cast;
                } else if (p != null) {
                    Map<String, Object> wrapper = new java.util.LinkedHashMap<>();
                    wrapper.put("value", p);
                    payloadMap = wrapper;
                } else {
                    // No payload key — treat the whole map as the payload
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cast = (Map<String, Object>) m;
                    payloadMap = cast;
                }
                return new StreamChunk(t == null ? null : String.valueOf(t), payloadMap);
            }
            Object t = invokeGetter(raw, "getType");
            Object p = invokeGetter(raw, "getPayload");
            Map<String, Object> payloadMap;
            if (p instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) p;
                payloadMap = cast;
            } else if (p != null) {
                Map<String, Object> wrapper = new java.util.LinkedHashMap<>();
                wrapper.put("value", p);
                payloadMap = wrapper;
            } else {
                payloadMap = Map.of();
            }
            return new StreamChunk(t == null ? null : String.valueOf(t), payloadMap);
        }
    }

    /**
     * Invocation parameters for {@link #invokeSubagentWithTrace}.
     * Mirrors the Python keyword-only args of the same name.
     */
    public record SubagentInvocation(Map<String, Object> inputs, Object session) {
    }

    /**
     * Invoker plug-in for the SDK's {@code TaskTool}. The runtime
     * layer calls {@link #registerTaskToolBridge(TaskToolInvoker)}
     * once at startup; the invoker decides (per call) whether to
     * route through the trace bridge or to fall through to the
     * pristine original {@code invoke} path.
     */
    public interface TaskToolInvoker {
        /**
         * Run the TaskTool. Implementations should:
         * <ol>
         *   <li>Inspect the active {@link DebugStreamLogger} via
         *       {@link DebugTraceContext#getDebugTraceLogger()}.</li>
         *   <li>If no debug run is active, or
         *       {@link DebugStreamLogger#capturesSubagentFlow()} is
         *       false, return {@code null} to signal "fall through
         *       to the pristine original path".</li>
         *   <li>Otherwise create the subagent, run it through
         *       {@link #invokeSubagentWithTrace(Subagent, SubagentInvocation, String)},
         *       and return the {@link Map} result.</li>
         * </ol>
         */
        Map<String, Object> invoke(Object parentSession, Map<String, Object> inputs);
    }

    /**
     * Run {@code subagent}, capturing its stream into the active
     * run's debug dump. Mirrors Python's
     * {@code invoke_subagent_with_trace}.
     *
     * <p>The {@code inputs} map's {@code query} field is the
     * subagent's prompt; {@code conversation_id} (if present) is
     * the sub-session id (mirrors the Python
     * {@code inputs.conversation_id} usage).
     */
    public static Map<String, Object> invokeSubagentWithTrace(
            Subagent subagent,
            SubagentInvocation invocation,
            String sourceLabel) {
        DebugStreamLogger dbg = DebugTraceContext.getDebugTraceLogger();
        if (dbg == null) {
            Object session = invocation.session();
            if (session != null) {
                String sid = sessionIdOf(session);
                if (sid != null && !sid.isEmpty()) {
                    dbg = DebugTraceContext.getDebugTraceLoggerForSession(sid);
                }
            }
        }
        if (dbg == null || !dbg.capturesSubagentFlow()) {
            return subagent.invoke(invocation.inputs(), invocation.session());
        }
        Object query = invocation.inputs() == null ? "" : invocation.inputs().get("query");
        dbg.beginSubagent(sourceLabel, query == null ? "" : String.valueOf(query));
        List<String> outputParts = new ArrayList<>();
        Map<String, Object> result = null;
        try {
            // Drain the subagent's stream from an ISOLATED session (session=null
            // in the Python original); the parent session is held by the
            // adapter to avoid the round-robin split described in the Python
            // comment block. The Java port passes through whatever session
            // the caller supplies; the server adapter sets session=null when
            // it forwards to this bridge.
            for (StreamChunk chunk : subagent.stream(invocation.inputs(), invocation.session())) {
                dbg.feedSubagent(sourceLabel, chunk);
                Map<String, Object> reduced = reduceStreamChunk(chunk, outputParts);
                if (reduced != null) {
                    result = reduced;
                }
            }
        } finally {
            dbg.endSubagent(sourceLabel, "ok");
        }
        if (result == null) {
            Map<String, Object> fallback = new java.util.LinkedHashMap<>();
            fallback.put("output", String.join("", outputParts));
            fallback.put("result_type", "answer");
            return fallback;
        }
        return result;
    }

    /**
     * Reduce a stream chunk to an invoke-style result dict (or
     * {@code null}). Mirrors Python's
     * {@code _reduce_stream_chunk} and the SDK's
     * {@code DeepAgent._result_from_stream_chunk} logic.
     */
    static Map<String, Object> reduceStreamChunk(StreamChunk chunk, List<String> outputParts) {
        Map<String, Object> payload = chunk.payload();
        if (payload == null) {
            return null;
        }
        String type = chunk.type();
        if ("llm_output".equals(type)) {
            Object content = payload.get("content");
            if (content instanceof String s) {
                outputParts.add(s);
            }
            return null;
        }
        if ("answer".equals(type)) {
            Map<String, Object> result = new java.util.LinkedHashMap<>(payload);
            result.putIfAbsent("result_type", "answer");
            if (!result.containsKey("output")) {
                Object content = result.get("content");
                if (content instanceof String s) {
                    outputParts.add(s);
                    result.put("output", s);
                } else {
                    return null;
                }
            }
            return result;
        }
        return null;
    }

    /**
     * Build a sub-session id. Mirrors Python's
     * {@code _build_sub_session_id}.
     */
    public static String buildSubSessionId(String parentSessionId, String subagentType) {
        String normalized = subagentType == null ? "" : subagentType.strip();
        if ("browser_agent".equals(normalized) || "verification_agent".equals(normalized)) {
            return parentSessionId + "_sub_" + normalized;
        }
        return parentSessionId + "_sub_" + normalized + "_"
                + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Register a {@link TaskToolInvoker}. Idempotent: a second call
     * is a no-op and returns {@code false}. Mirrors Python's
     * {@code apply_task_tool_debug_patch()} (which is itself
     * idempotent via a module-level flag).
     *
     * <p>The runtime layer (jiuwenswarm-agents or agent-core) is
     * expected to call this once at startup. The invoker decides
     * per call whether to route through
     * {@link #invokeSubagentWithTrace(Subagent, SubagentInvocation, String)}
     * or to fall through to the pristine SDK path.
     */
    public static boolean registerTaskToolBridge(TaskToolInvoker invoker) {
        if (invoker == null) {
            return false;
        }
        if (!PATCH_REGISTERED.compareAndSet(false, true)) {
            return false;
        }
        TASK_TOOL_INVOKER = invoker;
        LOG.info("[DebugTrace] task-tool invoker registered: {}", invoker.getClass().getName());
        return true;
    }

    /**
     * Return the registered invoker, or {@code null} when no
     * runtime layer has registered one. Mirrors the read-only
     * "is the patch applied?" check from the Python module.
     */
    public static TaskToolInvoker getRegisteredTaskToolInvoker() {
        return TASK_TOOL_INVOKER;
    }

    /** Test-only: clear the registered invoker. */
    public static void resetRegistration() {
        TASK_TOOL_INVOKER = null;
        PATCH_REGISTERED.set(false);
    }

    private static String sessionIdOf(Object session) {
        if (session == null) {
            return null;
        }
        try {
            Object id = session.getClass().getMethod("getSessionId").invoke(session);
            return id == null ? null : id.toString();
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static Object invokeGetter(Object target, String name) {
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
