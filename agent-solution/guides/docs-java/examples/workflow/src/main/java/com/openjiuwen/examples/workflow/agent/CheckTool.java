/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.workflow.agent;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.util.List;
import java.util.Map;

/**
 * A deterministic validation Tool used by the Workflow example.
 *
 * @since 2026-09-24
 */
public final class CheckTool extends LocalFunction {
    public CheckTool() {
        super(ToolCard.builder()
                        .id("check")
                        .name("check")
                        .description("Validate an amount and return a risk level")
                        .inputParams(Map.of(
                                "type", "object",
                                "properties", Map.of("total", Map.of(
                                        "type", "number",
                                        "description", "Amount to validate")),
                                "required", List.of("total")))
                        .build(),
                CheckTool::execute);
    }

    static Map<String, Object> execute(Map<String, Object> inputs) {
        Object raw = inputs.getOrDefault("total", 0);
        double total = raw instanceof Number number ? number.doubleValue() : 0;
        return Map.of("risk", total > 1000 ? "high" : "none");
    }
}
