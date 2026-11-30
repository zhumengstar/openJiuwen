/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.execution;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * LLM-callable tool that dispatches a loop-forest branch.
 *
 * @since 2026-08
 */
public final class ForkTool extends Tool {
    private final SubAgentExecutor executor;

    /**
     * Creates the fork tool.
     *
     * @param name tool name and id
     * @param description model-visible description
     * @param executor branch executor
     */
    public ForkTool(String name, String description, SubAgentExecutor executor) {
        super(ToolCard.builder().id(name).name(name).description(description)
                .inputParams(Map.of("type", "object", "properties",
                        Map.of("sub_goal", Map.of("type", "string", "description", "子任务目标")), "required",
                        List.of("sub_goal")))
                .build());
        this.executor = java.util.Objects.requireNonNull(executor, "executor");
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String subGoal = args == null ? "" : String.valueOf(args.getOrDefault("sub_goal", ""));
        String result = executor.execute(subGoal, subGoal);
        return Map.of("status", "completed", "result", result == null ? "" : result);
    }

    @Override
    public Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) {
        return List.<Object>of(invoke(args, kwargs)).iterator();
    }
}