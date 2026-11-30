/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team.runtime;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Serializable permission names delegated to one team member.
 *
 * <p>The record carries logical credential names only, never credential values.
 * Child scopes are always derived through {@link #intersect(TeamPermissionScope)}.
 */
public record TeamPermissionScope(Set<String> tools, Set<String> readRoots, Set<String> writeRoots,
        Set<String> networkHosts, Set<String> skills, Set<String> models, Set<String> credentials) {
    public TeamPermissionScope {
        tools = immutable(tools);
        readRoots = immutable(readRoots);
        writeRoots = immutable(writeRoots);
        networkHosts = immutable(networkHosts);
        skills = immutable(skills);
        models = immutable(models);
        credentials = immutable(credentials);
    }

    public static TeamPermissionScope denyAll() {
        return new TeamPermissionScope(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
    }

    /** Scope used when a Team template does not configure any narrowing policy. */
    public static TeamPermissionScope unrestricted() {
        Set<String> wildcard = Set.of("*");
        return new TeamPermissionScope(wildcard, wildcard, wildcard, wildcard, wildcard, wildcard, wildcard);
    }

    /** Return the requested subset that is also authorized by this parent scope. */
    public TeamPermissionScope intersect(TeamPermissionScope requested) {
        if (requested == null) {
            return this;
        }
        return new TeamPermissionScope(intersection(tools, requested.tools),
                intersection(readRoots, requested.readRoots), intersection(writeRoots, requested.writeRoots),
                intersection(networkHosts, requested.networkHosts), intersection(skills, requested.skills),
                intersection(models, requested.models), intersection(credentials, requested.credentials));
    }

    private static Set<String> intersection(Set<String> parent, Set<String> requested) {
        if (parent.contains("*")) {
            return requested;
        }
        LinkedHashSet<String> result = new LinkedHashSet<>(requested);
        result.retainAll(parent);
        return Set.copyOf(result);
    }

    private static Set<String> immutable(Set<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                result.add(value.strip());
            }
        }
        return Set.copyOf(result);
    }
}
