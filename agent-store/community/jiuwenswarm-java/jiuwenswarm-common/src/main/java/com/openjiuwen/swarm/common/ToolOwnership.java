/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.List;

/**
 * Single source of truth for how a tool instance is registered process-wide,
 * mirroring {@code jiuwenswarm/common/tool_ownership.py}.
 *
 * <p>Python's {@code Runner.resource_mgr} is a process-global registry, so every
 * tool needs an answer to one question: is this instance owned by one agent, or
 * shared by all of them? This module keeps the JiuWenSwarm hosts on exactly that
 * judgement instead of a parallel one:
 *
 * <ul>
 *   <li>{@code stateless=false} (the default): agent-owned. The id is qualified
 *       with the owner so concurrent agents never overwrite each other's
 *       instance, and teardown can reclaim it on cleanup.</li>
 *   <li>{@code stateless=true}: shared. The bare id is kept and a repeated
 *       registration is an idempotent no-op, so the first registered instance is
 *       the one everybody runs.</li>
 * </ul>
 *
 * <p>Callers inject a {@link ToolRegistry} implementation. Ownership is derived
 * from {@link ToolCard#isStateless()} and encoded in the registered id.
 *
 * @since 0.3.0
 */
public final class ToolOwnership {
    private ToolOwnership() {
    }

    /** Default stateless value when a card predates the flag (safe: agent-owned). */
    static final boolean DEFAULT_STATELESS = false;

    /** Global adapter for extracting a ToolCard from a tool instance. */
    private static ToolOwnershipAdapter adapter = tool -> {
        if (tool instanceof HasToolCard htc) {
            return htc.getCard();
        }
        return null;
    };

    /** Set the global adapter (for bridging to openjiuwen tool model). */
    public static void setAdapter(ToolOwnershipAdapter adapter) {
        ToolOwnership.adapter = adapter;
    }

    /** Extract a ToolCard from a tool via the global adapter. */
    static ToolCard getCard(Object tool) {
        return adapter.getCard(tool);
    }

    /**
     * Declare tool instances as shared across agents.
     *
     * @param tools tool instances to flag
     * @return the same list, so callers can wrap a build expression inline
     */
    public static List<Object> markStateless(List<Object> tools) {
        for (Object tool : tools) {
            ToolCard card = getCard(tool);
            if (card != null) {
                card.setStateless(true);
            }
        }
        return tools;
    }

    /**
     * Return the agent-qualified registration id for an owned tool.
     *
     * <p>Derived from {@code card.name} rather than {@code card.id} so
     * re-registering an already-qualified card is idempotent.
     *
     * @param card    card of the tool being registered
     * @param ownerId id of the agent owning this instance
     * @return the qualified id, {@code "{name}_{ownerId}"}
     */
    public static String qualifyToolId(ToolCard card, String ownerId) {
        return card.getName() + "_" + ownerId;
    }

    /**
     * Register one tool instance under the ownership its card declares.
     *
     * @param tool     tool instance to register
     * @param ownerId  owner of this instance, or {@code null} when the caller
     *                 has no agent scope (degrades to shared contract)
     * @param registry the process-wide tool registry
     */
    public static void registerTool(Object tool, String ownerId, ToolRegistry registry) {
        ToolCard card = getCard(tool);
        boolean stateless = card != null && card.isStateless();
        if (stateless || ownerId == null) {
            registry.addTool(tool, true);
            return;
        }
        card.setId(qualifyToolId(card, ownerId));
        registry.addTool(tool, false);
    }

    /**
     * Drop an owned tool's registration, leaving shared instances in place.
     *
     * @param tool     tool instance whose registration should be dropped
     * @param registry the process-wide tool registry
     */
    public static void unregisterTool(Object tool, ToolRegistry registry) {
        ToolCard card = getCard(tool);
        boolean stateless = card != null && card.isStateless();
        if (stateless) {
            return;
        }
        registry.removeTool(card.getId());
    }

    // ---- abstraction interfaces ----

    /** Extracts a {@link ToolCard} from a tool instance. */
    @FunctionalInterface
    public interface ToolOwnershipAdapter {
        ToolCard getCard(Object tool);
    }

    /** Implemented by tool classes that carry a {@link ToolCard}. */
    public interface HasToolCard {
        ToolCard getCard();
    }

    /** Card metadata for a tool instance. */
    public interface ToolCard {
        String getId();
        void setId(String id);
        String getName();
        boolean isStateless();
        void setStateless(boolean stateless);
    }

    /** Process-wide tool registry (mirrors {@code Runner.resource_mgr}). */
    @FunctionalInterface
    public interface ToolRegistry {
        void addTool(Object tool, boolean skipIfExists);

        default void removeTool(String id) {
            // optional override
        }
    }
}
