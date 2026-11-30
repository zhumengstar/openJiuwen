/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.runtime;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.extensions.agentos.model.AgentInfo;
import com.openjiuwen.swarm.extensions.agentos.model.AgentStatus;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** In-process AgentOS record and single-flight creation signal. */
public final class AgentRuntime {
    public static final String BUILTIN_AGENT_TYPE = "jiuwenswarm";

    private AgentInfo info;
    private final List<String> key;
    private final CompletableFuture<Void> settled;
    private int taskCount;
    private double lastActiveAt;
    private final Clock clock;

    public AgentRuntime(AgentInfo info, List<String> key, Clock clock) {
        this(info, key, new CompletableFuture<>(), 0, now(clock), clock);
    }

    private AgentRuntime(AgentInfo info, List<String> key, CompletableFuture<Void> settled, int taskCount,
            double lastActiveAt, Clock clock) {
        this.info = info;
        this.key = List.copyOf(key);
        this.settled = settled;
        this.taskCount = taskCount;
        this.lastActiveAt = lastActiveAt;
        this.clock = clock;
    }

    public synchronized void touch() { lastActiveAt = now(clock); }
    public synchronized boolean isReady() { return info.getStatus() == AgentStatus.READY; }
    public synchronized boolean isCreating() { return info.getStatus() == AgentStatus.CREATING; }
    public synchronized boolean isFailed() { return info.getStatus() == AgentStatus.FAILED; }
    public synchronized boolean isDeleted() { return info.getStatus() == AgentStatus.DELETED; }
    public synchronized AgentInfo getInfo() { return info.copy(); }
    public List<String> getKey() { return key; }
    public synchronized int getTaskCount() { return taskCount; }
    public synchronized double getLastActiveAt() { return lastActiveAt; }
    CompletableFuture<Void> settled() { return settled; }

    synchronized void acquire() { taskCount++; touch(); }
    synchronized void release() { taskCount = Math.max(0, taskCount - 1); touch(); }

    public synchronized AgentRuntime snapshot() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        done.complete(null);
        return new AgentRuntime(info.copy(), key, done, taskCount, lastActiveAt, clock);
    }

    public synchronized void attachToEnvelope(E2AEnvelope envelope) {
        Map<String, Object> context = envelope.getChannelContext() == null
                ? new LinkedHashMap<>() : envelope.getChannelContext();
        context.put("agent_id", info.getAgentId());
        context.put("agent_type", info.getAgentType());
        if (info.getSandboxId() != null) context.put("sandbox_id", info.getSandboxId());
        envelope.setChannelContext(context);
    }

    synchronized void markReady(AgentInfo created, AgentInfo base) {
        AgentInfo resolved = created == null ? base.copy() : created.copy();
        resolved.setAgentId(base.getAgentId());
        resolved.setUserId(base.getUserId());
        resolved.setAgentType(base.getAgentType());
        resolved.setStatus(AgentStatus.READY);
        resolved.setError(null);
        resolved.setUpdatedAt(now(clock));
        info = resolved;
        settled.complete(null);
    }

    synchronized void markFailed(Throwable error) {
        AgentInfo failed = info.copy();
        failed.setStatus(AgentStatus.FAILED);
        failed.setError(error == null ? "" : String.valueOf(error.getMessage()));
        failed.setUpdatedAt(now(clock));
        info = failed;
        settled.complete(null);
    }

    synchronized void markDeleted() {
        AgentInfo deleted = info.copy();
        deleted.setStatus(AgentStatus.DELETED);
        deleted.setError("agent deleted");
        deleted.setUpdatedAt(now(clock));
        info = deleted;
        settled.complete(null);
    }

    public static String normalizeAgentType(Object raw) {
        String value = raw == null ? "" : String.valueOf(raw).strip().toLowerCase();
        return value.isEmpty() ? BUILTIN_AGENT_TYPE : value;
    }

    static List<String> buildKey(List<String> fields, String userId, String agentType,
            Map<String, Object> additionalValues) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("user_id", userId);
        values.put("agent_type", agentType);
        if (additionalValues != null) values.putAll(additionalValues);
        List<String> key = new ArrayList<>();
        for (String field : fields) key.add(normalizeKeyValue(field, values.get(field)));
        return List.copyOf(key);
    }

    static String formatKey(List<String> key, List<String> fields) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(key.size(), fields.size()); i++) {
            parts.add(fields.get(i) + "=" + key.get(i));
        }
        return String.join(" ", parts);
    }

    private static String normalizeKeyValue(String field, Object raw) {
        String value = raw == null ? "" : String.valueOf(raw).strip();
        if ("agent_type".equals(field)) return normalizeAgentType(raw);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(("user_id".equals(field) ? "user_id is required"
                    : field + " is required by agent_key_fields"));
        }
        return value;
    }

    private static double now(Clock clock) { return clock.millis() / 1000.0; }
}
