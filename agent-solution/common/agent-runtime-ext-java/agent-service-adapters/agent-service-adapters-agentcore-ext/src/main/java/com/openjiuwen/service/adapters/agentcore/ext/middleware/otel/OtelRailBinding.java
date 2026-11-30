/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.extensions.tracerotel.OtelRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventCollector;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import io.opentelemetry.api.trace.Span;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Per-request binding of the session-filtered trajectory rail onto the agent instance.
 * Mirrors the ClientToolRail bind/unbind pattern: registration is synchronized on the
 * agent, DeepAgent is unwrapped to its inner agent, and a missing conversation id yields
 * a disabled no-op binding (trajectory stays off for that request).
 *
 * @since 2026-08-07
 */
public final class OtelRailBinding implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(OtelRailBinding.class);
    private static final WeakIdentityAgentUuidMap AGENT_INSTANCE_UUIDS = new WeakIdentityAgentUuidMap();

    private final Object lockAgent;
    private final BaseAgent railTarget;
    private final SessionFilteredAgentRail rail;
    private boolean closed;

    private OtelRailBinding(Object lockAgent, BaseAgent railTarget, SessionFilteredAgentRail rail) {
        this.lockAgent = lockAgent;
        this.railTarget = railTarget;
        this.rail = rail;
    }

    /**
     * Binds a trajectory rail for one request. Returns a disabled binding when the agent
     * or conversation id is absent, or when the agent type is unsupported.
     *
     * @param agent          agent instance or DeepAgent wrapper (may be null)
     * @param conversationId request conversation id (may be null/blank)
     * @param httpSpan       http root span for same-trace bridging (may be null)
     * @return the binding; always call {@link #close()} in a finally block
     */
    public static OtelRailBinding bind(Object agent, String conversationId, Span httpSpan) {
        return bind(agent, conversationId, httpSpan, null, null, null);
    }

    /**
     * Binds an instance's observation dependencies to this request's rail.
     *
     * @param agent agent instance or DeepAgent wrapper
     * @param conversationId request conversation id
     * @param httpSpan HTTP parent span, or null
     * @param stash instance egress context stash, or null for legacy mode
     * @param audit instance audit collector, or null
     * @param carrier instance trace carrier, or null
     * @return the binding to close after the request
     */
    public static OtelRailBinding bind(Object agent, String conversationId, Span httpSpan,
            EgressContextStash.Local stash, AuditEventCollector audit, TraceContextCarrier carrier) {
        if (agent == null || conversationId == null || conversationId.isBlank()) {
            if (conversationId == null || conversationId.isBlank()) {
                LOGGER.warn("otel trajectory disabled for request: missing conversationId");
            }
            return new OtelRailBinding(null, null, null);
        }
        if (agent instanceof DeepAgent deepAgent) {
            synchronized (deepAgent) {
                deepAgent.ensureInitialized();
                BaseAgent inner = deepAgent.getAgent();
                return installLocked(inner, deepAgent, new SessionFilteredAgentRail(
                        conversationId, new OtelRail(), httpSpan, stash, audit, carrier,
                        agentIdOf(inner), agentInstanceUuidOf(inner).orElse("")));
            }
        }
        if (agent instanceof BaseAgent baseAgent) {
            synchronized (baseAgent) {
                return installLocked(baseAgent, baseAgent, new SessionFilteredAgentRail(
                        conversationId, new OtelRail(), httpSpan, stash, audit, carrier,
                        agentIdOf(baseAgent), agentInstanceUuidOf(baseAgent).orElse("")));
            }
        }
        LOGGER.warn("otel trajectory disabled: unsupported agent type {}", agent.getClass().getSimpleName());
        return new OtelRailBinding(null, null, null);
    }

    /**
     * Resolves the agent's logical identity from its card.
     *
     * @param baseAgent runtime agent, absent when the harness did not expose one
     * @return the AgentCard id, or an empty string when the agent or its card is absent;
     *         the rail treats a blank id exactly like a missing one
     */
    private static String agentIdOf(BaseAgent baseAgent) {
        return Optional.ofNullable(baseAgent)
                .map(BaseAgent::getCard)
                .map(AgentCard::getId)
                .orElse("");
    }

    static Optional<String> agentInstanceUuidOf(BaseAgent baseAgent) {
        if (baseAgent == null) {
            return Optional.empty();
        }
        return Optional.of(AGENT_INSTANCE_UUIDS.getOrCreate(baseAgent));
    }

    /**
     * Stores one UUID per live agent object without using the agent's equals or hashCode methods.
     */
    private static final class WeakIdentityAgentUuidMap {
        private final Map<IdentityWeakReference, String> values = new HashMap<>();
        private final ReferenceQueue<BaseAgent> staleAgents = new ReferenceQueue<>();

        synchronized String getOrCreate(BaseAgent agent) {
            removeStaleEntries();
            IdentityWeakReference lookup = new IdentityWeakReference(agent, null);
            String uuid = values.get(lookup);
            if (uuid != null) {
                return uuid;
            }
            uuid = UUID.randomUUID().toString();
            values.put(new IdentityWeakReference(agent, staleAgents), uuid);
            return uuid;
        }

        private void removeStaleEntries() {
            Reference<? extends BaseAgent> stale = staleAgents.poll();
            while (stale != null) {
                if (stale instanceof IdentityWeakReference identityReference) {
                    values.remove(identityReference);
                }
                stale = staleAgents.poll();
            }
        }
    }

    private static final class IdentityWeakReference extends WeakReference<BaseAgent> {
        private final int identityHashCode;

        IdentityWeakReference(BaseAgent referent, ReferenceQueue<BaseAgent> queue) {
            super(referent, queue);
            identityHashCode = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHashCode;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof IdentityWeakReference reference)) {
                return false;
            }
            BaseAgent referent = get();
            return referent != null && referent == reference.get();
        }
    }

    private static OtelRailBinding installLocked(BaseAgent target, Object lockAgent, SessionFilteredAgentRail rail) {
        target.registerRail(rail);
        return new OtelRailBinding(lockAgent, target, rail);
    }

    /**
     * Returns whether this binding holds a live rail registration.
     *
     * @return true when the rail was bound
     */
    public boolean isEnabled() {
        return rail != null;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (lockAgent == null || rail == null) {
            return;
        }
        synchronized (lockAgent) {
            try {
                railTarget.unregisterRail(rail);
            } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException e) {
                LOGGER.warn("otel rail unregister failed: {}", e.getClass().getSimpleName());
            }
        }
    }
}
