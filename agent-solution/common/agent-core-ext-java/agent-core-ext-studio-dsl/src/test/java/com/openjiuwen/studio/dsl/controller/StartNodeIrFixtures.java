/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared workflow IR fixtures for controller tests that need a realistic {@code jiuwen.start}
 * component (demo bundle {@code 62e729c3} shape: {@code configs.systemFields/userFields.inputs}).
 *
 * @since 0.1.1
 */
public final class StartNodeIrFixtures {
    private StartNodeIrFixtures() {
    }

    /**
     * Builds a single-component workflow IR whose start node declares a required {@code query}
     * system field plus the given required string user fields.
     *
     * @param requiredUserFieldIds ids of required {@code String} user fields
     * @return workflow IR map ({@code workflowId} {@code wf-1}, {@code workflowName} 查订单)
     * @since 0.1.1
     */
    public static Map<String, Object> startNodeIr(String... requiredUserFieldIds) {
        Map<String, Object> sysQuery = new LinkedHashMap<>();
        sysQuery.put("id", "query");
        sysQuery.put("type", "string");
        sysQuery.put("required", true);
        sysQuery.put("description", "user input");
        Map<String, Object> sys = new LinkedHashMap<>();
        sys.put("inputs", List.of(sysQuery));

        List<Map<String, Object>> userInputs = new ArrayList<>();
        for (String id : requiredUserFieldIds) {
            Map<String, Object> field = new LinkedHashMap<>();
            field.put("id", id);
            field.put("type", "String");
            field.put("required", true);
            field.put("description", id + " 描述");
            userInputs.add(field);
        }
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("inputs", userInputs);

        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("systemFields", sys);
        configs.put("userFields", user);
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("type", "jiuwen.start");
        node.put("inputs", Map.of("userFields", user, "systemFields", sys));
        node.put("configs", configs);
        return new LinkedHashMap<>(Map.of(
                "workflowId", "wf-1", "workflowName", "查订单",
                "description", "查订单工作流",
                "components", List.of(node)));
    }
}
