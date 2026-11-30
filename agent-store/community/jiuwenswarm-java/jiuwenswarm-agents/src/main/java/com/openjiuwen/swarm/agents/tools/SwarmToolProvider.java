/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.List;

/** Supplies one deterministic, independently testable family of Agent tools. */
public interface SwarmToolProvider {
    /** Stable provider identifier used for diagnostics and duplicate detection. */
    String id();

    /** Lower values are assembled first. */
    default int order() {
        return 100;
    }

    /** Build tools for one Agent workspace. */
    List<Tool> createTools(SwarmToolContext context);
}
