/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.tools.browser.BrowserAgentRuntime;
import com.openjiuwen.harness.tools.browser.BrowserRuntimeTools;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Browser tools exposed only when a process-owned browser runtime is explicitly bound. */
public final class BrowserToolProvider implements SwarmToolProvider {
    @Override
    public String id() {
        return "swarm.browser";
    }

    @Override
    public int order() {
        return 60;
    }

    @Override
    public List<Tool> createTools(SwarmToolContext context) {
        BrowserAgentRuntime runtime = context.runtimeBindings().browserRuntime();
        if (runtime == null) {
            return List.of();
        }
        List<Tool> tools = new ArrayList<>();
        tools.add(ToolSupport.contextFunction("swarm.browser.task", "browser_task",
                "Run a task through the configured browser runtime.",
                ToolSupport.schema(Map.of("task", ToolSupport.stringProperty("Complete browser objective"),
                        "timeout_seconds", ToolSupport.integerProperty("Task timeout", 1, 600)), List.of("task")),
                (input, kwargs) -> {
                    try {
                        return ToolSupport.success(runtime.runBrowserTask(ToolSupport.text(input.get("task")),
                                ToolSupport.sessionId(kwargs), UUID.randomUUID().toString(),
                                ToolSupport.integer(input.get("timeout_seconds"), 60, 1, 600)));
                    } catch (Exception error) {
                        return ToolSupport.failure("BROWSER_FAILED", error.getMessage());
                    }
                }));
        tools.addAll(BrowserRuntimeTools.buildBrowserRuntimeToolFunctions(runtime, "swarm.browser"));
        return List.copyOf(tools);
    }
}
