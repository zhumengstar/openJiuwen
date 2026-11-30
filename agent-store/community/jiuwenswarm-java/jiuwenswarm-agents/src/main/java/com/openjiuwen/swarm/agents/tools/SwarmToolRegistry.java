/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Deterministically assembles JiuwenSwarm-owned tools and rejects ambiguous names. */
public final class SwarmToolRegistry {
    private final Map<String, SwarmToolProvider> providers = new LinkedHashMap<>();

    /** Create the first-party registry used by the single-Agent runtime. */
    public static SwarmToolRegistry defaults() {
        return new SwarmToolRegistry()
                .register(new WorkspaceToolProvider())
                .register(new SendFileToolProvider())
                .register(new CommandToolProvider())
                .register(new WebToolProvider())
                .register(new TodoToolProvider())
                .register(new MemoryToolProvider())
                .register(new CronToolProvider())
                .register(new BrowserToolProvider())
                .register(new MultimodalToolProvider())
                .register(new TeamToolProvider())
                .register(new ExternalScriptToolProvider());
    }

    /** Register a provider. Provider identifiers must be globally unique. */
    public SwarmToolRegistry register(SwarmToolProvider provider) {
        if (provider == null || provider.id() == null || provider.id().isBlank()) {
            throw new IllegalArgumentException("tool provider and provider id are required");
        }
        SwarmToolProvider previous = providers.putIfAbsent(provider.id(), provider);
        if (previous != null) {
            throw new IllegalArgumentException("duplicate tool provider id: " + provider.id());
        }
        return this;
    }

    /** Build an ordered immutable tool list for the supplied workspace. */
    public List<Tool> build(SwarmToolContext context) {
        List<SwarmToolProvider> orderedProviders = providers.values().stream()
                .sorted(Comparator.comparingInt(SwarmToolProvider::order).thenComparing(SwarmToolProvider::id))
                .toList();
        Map<String, Tool> tools = new LinkedHashMap<>();
        for (SwarmToolProvider provider : orderedProviders) {
            List<Tool> provided = provider.createTools(context);
            if (provided == null) {
                continue;
            }
            for (Tool tool : provided) {
                if (tool == null || tool.getCard() == null || tool.getCard().getName() == null
                        || tool.getCard().getName().isBlank()) {
                    throw new IllegalArgumentException("provider " + provider.id() + " returned an unnamed tool");
                }
                String name = tool.getCard().getName();
                if (tools.putIfAbsent(name, tool) != null) {
                    throw new IllegalArgumentException("duplicate tool name: " + name);
                }
            }
        }
        return List.copyOf(new ArrayList<>(tools.values()));
    }
}
