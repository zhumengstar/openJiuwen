/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.agentteams.tools.TeamBackend;
import com.openjiuwen.harness.tools.CronToolBackend;
import com.openjiuwen.harness.tools.browser.BrowserAgentRuntime;

/** Optional process-owned runtimes used by tools that cannot safely self-start. */
public record SwarmToolRuntimeBindings(CronToolBackend cronBackend, BrowserAgentRuntime browserRuntime,
        TeamBackend teamBackend, String teamRole, SwarmMultimodalBackend multimodalBackend,
        TeamToolRuntime teamToolRuntime, ManagedCommandRuntime commandRuntime) {
    /** Compatibility constructor for embedders using the Agent Core Team backend. */
    public SwarmToolRuntimeBindings(CronToolBackend cronBackend, BrowserAgentRuntime browserRuntime,
            TeamBackend teamBackend, String teamRole, SwarmMultimodalBackend multimodalBackend) {
        this(cronBackend, browserRuntime, teamBackend, teamRole, multimodalBackend, null, null);
    }

    /** Compatibility constructor for callers binding the Swarm Team runtime. */
    public SwarmToolRuntimeBindings(CronToolBackend cronBackend, BrowserAgentRuntime browserRuntime,
            TeamBackend teamBackend, String teamRole, SwarmMultimodalBackend multimodalBackend,
            TeamToolRuntime teamToolRuntime) {
        this(cronBackend, browserRuntime, teamBackend, teamRole, multimodalBackend, teamToolRuntime, null);
    }

    public static SwarmToolRuntimeBindings none() {
        return new SwarmToolRuntimeBindings(null, null, null, "leader", null, null, null);
    }

    /** Return a copy bound to one project-scoped command runtime. */
    public SwarmToolRuntimeBindings withCommandRuntime(ManagedCommandRuntime runtime) {
        return new SwarmToolRuntimeBindings(cronBackend, browserRuntime, teamBackend, teamRole,
                multimodalBackend, teamToolRuntime, runtime);
    }

    public SwarmToolRuntimeBindings {
        teamRole = teamRole == null || teamRole.isBlank() ? "leader" : teamRole;
    }
}
