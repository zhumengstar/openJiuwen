/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.service.spec.dto.ServeRequest;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Tenant-aware request facade over one process-owned {@link AgentManager}.
 *
 * <p>Unlike the Python compatibility singleton, this class has explicit
 * application ownership. It contains no second runtime cache and is closed by
 * the owning {@link com.openjiuwen.service.spec.spi.AgentHandler}.
 *
 * @since 0.2.5
 */
public final class TenantAgentPool implements AutoCloseable {
    private final AgentManager manager;

    /** Create an explicitly owned tenant pool. */
    public TenantAgentPool(AgentManager manager) {
        this.manager = Objects.requireNonNull(manager, "manager");
    }

    /** Acquire a task lease using the runtime's protocol-neutral request. */
    public CompletableFuture<AgentLease> acquire(ServeRequest request) {
        Objects.requireNonNull(request, "request");
        Map<String, Object> metadata = mergedMetadata(request);
        String tenant = firstText(request.getTenantId(), metadata.get("tenant_id"), request.getUserId(), "default");
        String session = firstText(request.getConversationId());
        if (session.isEmpty()) {
            return CompletableFuture.failedFuture(
                    new AgentPoolException("BAD_REQUEST", "conversationId is required for agent acquisition"));
        }
        String owner = firstText(metadata.get("request_id"), metadata.get("stream_id"));
        if (owner.isEmpty()) {
            owner = "task-" + UUID.randomUUID();
        }
        AgentManager.Revisions defaults = manager.revisions();
        AgentManager.Revisions revisions = new AgentManager.Revisions(
                firstText(metadata.get("channel_policy_revision"), defaults.channelPolicy()),
                firstText(metadata.get("model_tool_revision"), defaults.modelTools()),
                firstText(metadata.get("skill_revision"), defaults.skills()),
                firstText(metadata.get("runtime_revision"), defaults.runtime()));
        AgentManager.RequestScope scope = new AgentManager.RequestScope(tenant, session, owner,
                firstText(metadata.get("channel_id"), metadata.get("channel"), "default"),
                firstText(metadata.get("mode"), "agent"), firstText(metadata.get("work_mode"), "work"),
                firstText(metadata.get("sub_mode")),
                firstText(metadata.get("project_id"), "default"),
                firstText(metadata.get("project_dir"), metadata.get("workspace_dir")),
                firstText(metadata.get("model_name")), firstText(metadata.get("model_revision"), "unconfigured"),
                revisions);
        return manager.acquire(scope);
    }

    /** Release an acquired task once. */
    public boolean complete(AgentLease lease) {
        return manager.complete(lease);
    }

    /** Cancel one tenant/session task without touching another tenant. */
    public CompletableFuture<Boolean> cancel(String tenantId, String sessionId, String ownerId) {
        return manager.cancel(tenantId, sessionId, ownerId);
    }

    /** Drain all cached runtimes belonging to one tenant. */
    public int drainTenant(String tenantId) {
        return manager.drainTenant(tenantId);
    }

    /** Apply behavior revisions and drain stale entries. */
    public int updateRevisions(AgentManager.Revisions revisions) {
        return manager.updateRevisions(revisions);
    }

    /** Return non-sensitive lifecycle diagnostics. */
    public Map<String, Object> diagnostics() {
        return manager.diagnosticPayload();
    }

    /** Return the owned manager for explicit composition and tests. */
    public AgentManager manager() {
        return manager;
    }

    @Override
    public void close() {
        manager.close();
    }

    private static Map<String, Object> mergedMetadata(ServeRequest request) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (request.getMetadata() != null) {
            metadata.putAll(request.getMetadata());
        }
        request.lastUserMessageMetadata().forEach(metadata::putIfAbsent);
        return metadata;
    }

    private static String firstText(Object... candidates) {
        for (Object candidate : candidates) {
            if (candidate != null && !candidate.toString().isBlank()) {
                return candidate.toString().trim();
            }
        }
        return "";
    }
}
