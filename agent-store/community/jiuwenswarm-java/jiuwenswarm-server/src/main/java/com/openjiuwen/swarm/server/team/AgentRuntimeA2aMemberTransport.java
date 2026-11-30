/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.fasterxml.jackson.core.type.TypeReference;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.common.Json;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Team-member transport backed by agent-runtime-java's public A2A client SPI. */
public final class AgentRuntimeA2aMemberTransport implements TeamMemberTransport {
    private final RemoteAgentCaller caller;
    private final A2ARemoteAgentCardRegistry registry;
    private final RemoteMemberLifecycleManager lifecycle;

    public AgentRuntimeA2aMemberTransport(RemoteAgentCaller caller, A2ARemoteAgentCardRegistry registry) {
        this(caller, registry, null);
    }

    public AgentRuntimeA2aMemberTransport(RemoteAgentCaller caller, A2ARemoteAgentCardRegistry registry,
            RemoteMemberLifecycleManager lifecycle) {
        this.caller = java.util.Objects.requireNonNull(caller, "caller");
        this.registry = java.util.Objects.requireNonNull(registry, "registry");
        this.lifecycle = lifecycle;
    }

    @Override
    public String type() {
        return "a2a";
    }

    @Override
    public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
        if (request.remoteAgentName().isEmpty()) {
            return CompletableFuture.failedFuture(new RemoteMemberException(
                    "REMOTE_AGENT_REQUIRED", "remote agent name is required"));
        }
        RemoteMemberLifecycleManager.Lease lease;
        try {
            lease = lifecycle == null ? null : lifecycle.acquire(request.remoteAgentName());
        } catch (RemoteMemberLifecycleManager.RemoteLifecycleException error) {
            return CompletableFuture.failedFuture(error);
        }
        RemoteAgentEntry entry = lease == null
                ? registry.get(request.remoteAgentName()).orElse(null) : lease.entry();
        if (entry == null) {
            closeLease(lease);
            return CompletableFuture.failedFuture(new RemoteMemberException(
                    "REMOTE_AGENT_NOT_FOUND", "remote agent is not registered"));
        }
        Set<String> advertised = advertisedCapabilities(entry);
        if (!advertised.containsAll(request.requiredCapabilities())) {
            closeLease(lease);
            return CompletableFuture.failedFuture(new RemoteMemberException(
                    "CAPABILITY_MISMATCH", "remote agent does not advertise all required capabilities"));
        }
        if (entry.card().securityRequirements() != null && !entry.card().securityRequirements().isEmpty()
                && request.permissions().credentials().isEmpty()) {
            closeLease(lease);
            return CompletableFuture.failedFuture(new RemoteMemberException(
                    "REMOTE_AUTH_REQUIRED", "remote authentication was not explicitly delegated"));
        }

        Map<String, Object> metadata = new LinkedHashMap<>(request.metadata());
        metadata.put("session_id", request.sessionId());
        metadata.put("tenant_id", request.tenantId());
        metadata.put("team_id", request.teamId());
        metadata.put("parent_task_id", request.parentTaskId());
        metadata.put("member_id", request.memberId());
        metadata.put("request_id", request.requestId());
        metadata.put("stream_id", request.streamId());
        metadata.put("delegated_tools", request.permissions().tools());
        metadata.put("delegated_skills", request.permissions().skills());
        metadata.put("delegated_models", request.permissions().models());
        metadata.put("delegated_credential_names", request.permissions().credentials());
        RemoteCall call = new RemoteCall(request.remoteAgentName(), request.prompt(),
                emptyToNull(request.remoteContextId()), emptyToNull(request.remoteTaskId()), metadata,
                Map.of("member_id", request.memberId()), true);

        CompletableFuture<RemoteCallOutcome> source;
        try {
            RemoteAgentCaller.EventObserver observer = new RemoteAgentCaller.EventObserver() {
                @Override
                public void onStatus(TaskStatusUpdateEvent event) {
                    events.emit(new TransportEvent("team.member.status", statusPayload(event)));
                }

                @Override
                public void onArtifact(TaskArtifactUpdateEvent event) {
                    events.emit(new TransportEvent("team.message.delta", artifactPayload(event)));
                }
            };
            source = lease == null ? caller.callOutcome(call, observer)
                    : lease.start(() -> caller.callOutcome(call, observer));
        } catch (RuntimeException error) {
            closeLease(lease);
            reportFailure(request.remoteAgentName(), lease, error);
            return CompletableFuture.failedFuture(error);
        }
        if (source == null) {
            closeLease(lease);
            return CompletableFuture.failedFuture(new RemoteMemberException(
                    "REMOTE_TRANSPORT_INVALID", "remote caller returned no lifecycle future"));
        }

        CompletableFuture<Outcome> result = new CompletableFuture<>();
        source.whenComplete((outcome, error) -> {
            closeLease(lease);
            if (error != null) {
                reportFailure(request.remoteAgentName(), lease, error);
                result.completeExceptionally(error);
                return;
            }
            result.complete(mapOutcome(outcome));
        });
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) {
                source.cancel(true);
            }
        });
        return result;
    }

    private void reportFailure(String agentName, RemoteMemberLifecycleManager.Lease lease, Throwable error) {
        if (lifecycle != null) {
            if (lease == null) {
                lifecycle.reportFailure(agentName, error);
            } else {
                lifecycle.reportFailure(lease, error);
            }
        }
    }

    private static void closeLease(RemoteMemberLifecycleManager.Lease lease) {
        if (lease != null) {
            lease.close();
        }
    }

    private static Outcome mapOutcome(RemoteCallOutcome outcome) {
        if (outcome == null || outcome.remoteState() == null) {
            return Outcome.failed("REMOTE_PROTOCOL_ERROR", "remote call completed without a state", "");
        }
        String state = switch (outcome.remoteState()) {
            case TASK_STATE_COMPLETED -> "completed";
            case TASK_STATE_CANCELED -> "cancelled";
            case TASK_STATE_REJECTED -> "rejected";
            case TASK_STATE_INPUT_REQUIRED, TASK_STATE_AUTH_REQUIRED -> "input_required";
            default -> "failed";
        };
        String code = "failed".equals(state) ? safe(outcome.resultCategory()) : "";
        String message = outcome.remoteFailure() == null ? "" : "remote agent reported a structured failure";
        return new Outcome(state, safe(outcome.result()), safe(outcome.remoteTaskId()), code, message);
    }

    private static Set<String> advertisedCapabilities(RemoteAgentEntry entry) {
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        List<AgentSkill> skills = entry.card().skills();
        if (skills == null) {
            return Set.of();
        }
        for (AgentSkill skill : skills) {
            add(result, skill.id());
            add(result, skill.name());
            if (skill.tags() != null) {
                skill.tags().forEach(tag -> add(result, tag));
            }
        }
        return Set.copyOf(result);
    }

    private static void add(Set<String> values, String value) {
        if (value != null && !value.isBlank()) {
            values.add(value.strip());
        }
    }

    private static Map<String, Object> statusPayload(TaskStatusUpdateEvent event) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("remote_task_id", safe(event.taskId()));
        payload.put("remote_context_id", safe(event.contextId()));
        payload.put("final", event.isFinal());
        if (event.status() != null && event.status().state() != null) {
            payload.put("state", event.status().state().name());
        }
        return payload;
    }

    private static Map<String, Object> artifactPayload(TaskArtifactUpdateEvent event) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("remote_task_id", safe(event.taskId()));
        payload.put("remote_context_id", safe(event.contextId()));
        payload.put("append", Boolean.TRUE.equals(event.append()));
        payload.put("last_chunk", Boolean.TRUE.equals(event.lastChunk()));
        if (event.artifact() != null) {
            Map<String, Object> artifact = Json.MAPPER.convertValue(event.artifact(), new TypeReference<>() { });
            payload.put("artifact", sanitize(artifact));
        }
        return payload;
    }

    private static Object sanitize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                String name = String.valueOf(key);
                String normalized = name.toLowerCase(Locale.ROOT);
                if (!normalized.matches(".*(secret|token|password|api[_-]?key|authorization).*")) {
                    result.put(name, sanitize(item));
                }
            });
            return result;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> result = new ArrayList<>(collection.size());
            collection.forEach(item -> result.add(sanitize(item)));
            return result;
        }
        return value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    /** Explicit remote-member failure; callers must not replace it with local execution. */
    public static final class RemoteMemberException extends RuntimeException {
        private final String code;

        public RemoteMemberException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
