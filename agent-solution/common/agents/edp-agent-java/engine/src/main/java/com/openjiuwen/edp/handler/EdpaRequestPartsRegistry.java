/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Request-level bypass registry for non-text request parts.
 *
 * <p>When the agent runs under DeepAgent's task-loop path, {@code run_context} is not
 * propagated to the rail callback extra (agentcore 0.1.15 gap). This registry allows
 * {@code EdpaExtHandler} to register the request parts before agent execution and
 * the rail to resolve them as a fallback when {@code ctx.extra.run_context} is unavailable.</p>
 *
 * <p>Lifecycle contract (enforced by {@code EdpaExtHandler}):</p>
 * <ul>
 *     <li>Before agent execution: {@link #register} with the conversationId and request parts
 *         (empty list when no attachments — prevents stale data from a previous request
 *         on the same conversation)</li>
 *     <li>After agent execution (in finally): {@link #unregister} to release the base64 payload</li>
 * </ul>
 *
 * <p>Thread safety: backed by {@link LinkedHashMap} with {@link ReentrantLock};
 * task-loop threads can safely resolve while the request thread registers/cleans up.</p>
 *
 * <p><b>OOM protection (Issue #414):</b> the registry is bounded to {@value #MAX_REGISTRY_SIZE}
 * entries using LRU eviction. When the limit is exceeded, the least recently accessed entry
 * is removed. This prevents unbounded memory growth under high-volume multi-session traffic
 * where production code registers but never calls {@code unregister}.</p>
 *
 * <p>This is a transitional measure. Once agentcore fixes the {@code run_context} passthrough
 * in {@code DeepAgent.executeCoreLoopRound}, the fallback in the rail becomes dead code
 * and can be removed in a follow-up MR.</p>
 *
 * @since 2026-09-11
 */
public final class EdpaRequestPartsRegistry {
    /** 最大缓存条目数，防止 OOM。每个 entry 约 100~150 字节，10000 条约 1.5MB。 */
    private static final int MAX_REGISTRY_SIZE = 10000;

    private static final ReentrantLock LOCK = new ReentrantLock();

    // LRU 顺序的 Map：accessOrder=true 表示按访问时间排序（最近访问在末尾）
    private static final LinkedHashMap<String, List<Map<String, Object>>> REGISTRY =
        new LinkedHashMap<>(256, 0.75f, true);

    private EdpaRequestPartsRegistry() {
    }

    /**
     * Register request parts for a conversation.
     *
     * <p>Must be called unconditionally (empty list for no attachments) to prevent
     * stale data from a previous request on the same conversation.</p>
     *
     * <p>When the registry exceeds {@value #MAX_REGISTRY_SIZE} entries, the least recently
     * accessed entry is evicted (LRU policy).</p>
     *
     * @param conversationId the conversation id (used as registry key)
     * @param parts non-text request parts (may be empty, never null)
     */
    public static void register(String conversationId, List<Map<String, Object>> parts) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        LOCK.lock();
        try {
            REGISTRY.put(conversationId, parts != null ? parts : List.of());
            // 超过上限时淘汰最旧条目（LRU）
            while (REGISTRY.size() > MAX_REGISTRY_SIZE) {
                String oldest = REGISTRY.keySet().iterator().next();
                REGISTRY.remove(oldest);
            }
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * Register request parts extracted from runner inputs (call before agent execution).
     *
     * <p>Skip on interrupt-resume inputs (query is not a String, e.g. InteractiveInput):
     * a task spans multiple interrupt-resume cycles, and the parts registered by the
     * original request must stay resolvable until the task completes. The runtime
     * resume path does not carry {@code run_context}, so re-registering would clobber
     * the original parts with an empty list.</p>
     *
     * <p>Fresh requests register unconditionally (empty list when no attachments),
     * overwriting any previous entry for the conversation. There is no per-request
     * unregister: the interrupt-resume cycle would end the first executeAgent call
     * mid-task. The entry is simply overwritten by the next fresh request on the
     * same conversation (conversations are serialized against concurrent tasks by
     * the agent manager, so the leak is bounded to one entry per conversation).</p>
     *
     * @param inputs runner inputs (same shape as EdpaAttachmentManifests input)
     */
    public static void registerFromInputs(Map<String, Object> inputs) {
        if (inputs == null) {
            return;
        }
        Object query = inputs.get("query");
        if (query != null && !(query instanceof String)) {
            return; // interrupt-resume: keep the original request's parts
        }
        register(String.valueOf(inputs.get("conversation_id")), extractRequestParts(inputs));
    }

    /**
     * Extracts non-text request parts from inputs.run_context.request_parts.
     *
     * @param inputs runner inputs carrying the run_context
     * @return the non-text request parts, or an empty list when absent
     */
    private static List<Map<String, Object>> extractRequestParts(Map<String, Object> inputs) {
        if (inputs.get("run_context") instanceof Map<?, ?> rc
                && rc.get("request_parts") instanceof List<?> rawList) {
            List<Map<String, Object>> result = new ArrayList<>(rawList.size());
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> entry = (Map<String, Object>) map;
                    result.add(entry);
                }
            }
            return result;
        }
        return List.of();
    }

    /**
     * Resolve request parts for a conversation (fallback when run_context is unavailable
     * in callback extra).
     *
     * <p>Access updates the LRU order: recently resolved entries are moved to the end
     * of the eviction queue, reducing their likelihood of being evicted.</p>
     *
     * @param conversationId the conversation id
     * @return the registered parts, or an empty list when not registered
     */
    public static List<Map<String, Object>> resolve(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        LOCK.lock();
        try {
            List<Map<String, Object>> parts = REGISTRY.get(conversationId);
            return parts != null ? parts : List.of();
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * Unregister request parts for a conversation (cleanup after agent execution).
     *
     * @param conversationId the conversation id
     */
    public static void unregister(String conversationId) {
        if (conversationId != null && !conversationId.isBlank()) {
            LOCK.lock();
            try {
                REGISTRY.remove(conversationId);
            } finally {
                LOCK.unlock();
            }
        }
    }

    /**
     * Clear the entire registry (for testing and emergency cleanup).
     */
    public static void clear() {
        LOCK.lock();
        try {
            REGISTRY.clear();
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * Returns the current number of registered entries (for testing and monitoring).
     *
     * @return the current registry size
     */
    public static int size() {
        LOCK.lock();
        try {
            return REGISTRY.size();
        } finally {
            LOCK.unlock();
        }
    }
}
