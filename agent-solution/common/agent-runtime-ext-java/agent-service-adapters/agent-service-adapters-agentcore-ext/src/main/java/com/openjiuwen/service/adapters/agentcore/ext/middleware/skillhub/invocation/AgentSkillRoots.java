/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Complete scan roots and their owners for one actual Agent.
 *
 * @since 2026-10-23
 */
public final class AgentSkillRoots {
    private final Map<Path, String> roots = new LinkedHashMap<>();
    private long revision;

    /**
     * Registers a business-owned skill root; re-registering the same normalized path replaces its
     * owner.
     *
     * @param root business skill root directory to register
     * @param owner logical owner recorded for attribution
     */
    public synchronized void register(Path root, String owner) {
        Path normalized = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        String previous = roots.putIfAbsent(normalized, Objects.requireNonNull(owner, "owner"));
        if (previous != null && !previous.equals(owner)) {
            throw new IllegalArgumentException("Skill root already belongs to " + previous + ": " + normalized);
        }
        if (previous == null) {
            revision++;
        }
    }

    /**
     * Marks the registered roots stale so the next refresh re-reads them from disk instead of
     * reusing the revision.
     */
    public synchronized void markDirty() {
        revision++;
    }

    /**
     * Returns the registered roots in registration order.
     *
     * @return immutable snapshot of the registered roots
     */
    public synchronized List<Path> paths() {
        return List.copyOf(roots.keySet());
    }

    public synchronized long revision() {
        return revision;
    }
}
