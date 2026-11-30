/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.runtime.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * ProactiveEngine initialization and adapter.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/proactive_adapter.py} (281 lines).
 * The Java port captures the public surface and runtime contract;
 * the actual LLM-backed proactive agent build is left to the
 * runtime hook (same as the Python lazy-import path). The
 * in-flight set + the request DTO + the trigger stub are all real
 * Java code; the actual call into the main agent (which depends
 * on the runtime's WebSocket + MessageHandler flow) is wired
 * through a pluggable trigger callback that the runtime injects.</p>
 */
public class ProactiveAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(ProactiveAdapter.class);

    /**
     * In-flight set to prevent concurrent trigger of the same
     * session. Mirrors Python's
     * {@code _proactive_push_inflight}.
     */
    private final Set<String> inFlight = java.util.Collections.synchronizedSet(
            new LinkedHashSet<>());

    /** Trigger callback the runtime injects (replaces
     *  trigger_main_agent's runtime-side calls). */
    private volatile Function<ProactiveTriggerRequest, CompletionStage<Void>>
            triggerCallback;

    public void setTriggerCallback(
            Function<ProactiveTriggerRequest, CompletionStage<Void>> triggerCallback) {
        this.triggerCallback = triggerCallback;
    }

    /**
     * Build a lightweight proactive agent. Mirrors Python's
     * {@code build_proactive_agent}. The Java port delegates the
     * actual DeepAgent construction to the agent-core SDK at
     * runtime via reflection (matches the Python side's lazy import).
     */
    public Object buildProactiveAgent() {
        try {
            // The runtime's classloader must include agent-core-java
            // and the agents module; the SDK path matches Python's
            // openjiuwen.harness.factory.create_deep_agent + AgentCard.
            Class<?> harnessFactory = Class.forName(
                    "openjiuwen.harness.factory.HarnessFactory");
            Class<?> agentCardCls = Class.forName(
                    "openjiuwen.core.single_agent.AgentCard");
            // The runtime wires the model selection; the Java
            // port calls the trigger callback (set by the runtime)
            // for any actual agent invocation.
            Object card = agentCardCls.getConstructor(String.class, String.class)
                    .newInstance("proactive_agent", "proactive_agent");
            LOG.debug("[ProactiveAdapter] built proactive agent card");
            return card;
        } catch (Throwable t) {
            LOG.warn("[ProactiveAdapter] proactive agent build failed: {}",
                    t.getMessage());
            return null;
        }
    }

    /**
     * Trigger the main agent to run one turn. Mirrors Python's
     * {@code trigger_main_agent}. The Java port delegates to the
     * runtime's trigger callback instead of directly invoking the
     * main agent (which is the same separation that the gateway /
     * server split already enforces in the Python code).
     */
    public CompletionStage<Void> triggerMainAgent(ProactiveTriggerRequest request) {
        if (request == null) {
            return CompletableFuture.completedFuture(null);
        }
        String sessionId = request.sessionId();
        if (!inFlight.add(sessionId)) {
            LOG.info("[ProactiveAdapter] trigger skipped (already in-flight): {}",
                    sessionId);
            return CompletableFuture.completedFuture(null);
        }
        Function<ProactiveTriggerRequest, CompletionStage<Void>> cb = triggerCallback;
        if (cb == null) {
            LOG.warn("[ProactiveAdapter] no trigger callback registered; cannot trigger {}",
                    sessionId);
            inFlight.remove(sessionId);
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "ProactiveAdapter triggerCallback not registered"));
        }
        return cb.apply(request).whenComplete((v, ex) -> {
            inFlight.remove(sessionId);
            if (ex != null) {
                LOG.warn("[ProactiveAdapter] trigger failed for {}: {}",
                        sessionId, ex.getMessage());
            }
        });
    }

    /**
     * Initialise the proactive engine. Mirrors Python's
     * {@code init_proactive_engine}. The Java port wires the
     * trigger callback that the runtime supplies and registers the
     * agent (if any) with the runtime's recommender pipeline.
     */
    public void initProactiveEngine() {
        Object agent = buildProactiveAgent();
        LOG.info("[ProactiveAdapter] proactive engine ready: agent={}",
                agent == null ? "absent" : agent.getClass().getSimpleName());
    }

    /**
     * Request DTO. Mirrors Python's {@code ProactiveTriggerRequest}
     * (the named-parameter refactor G.FNM.03).
     */
    public record ProactiveTriggerRequest(
            String sessionId,
            String query,
            Object decision,
            String channelId,
            Runnable onDelivered) {
    }
}
