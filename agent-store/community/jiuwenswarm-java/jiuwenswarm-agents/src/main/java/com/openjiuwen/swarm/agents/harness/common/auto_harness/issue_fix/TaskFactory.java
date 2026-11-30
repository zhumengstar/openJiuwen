/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.issue_fix;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Task construction helpers for GitCode issue-fix runs.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.issue_fix.task_factory}.
 */
public final class TaskFactory {

    private TaskFactory() {
    }

    /**
     * Build a structured auto-harness task map for one GitCode issue.
     *
     * <p>Risk decision 9: Python uses {@code OptimizationTask} dataclass from
     * {@code openjiuwen.rsi.auto_harness.schema}. Until the Java equivalent
     * is confirmed in agent-core-java, we return a plain {@code Map} with
     * the same field names.
     *
     * @param issueNumber GitCode issue number
     * @param query       issue description / query
     * @return task map with topic, description, issue_ref, status
     */
    public static Map<String, Object> buildIssueFixTask(int issueNumber, String query) {
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("topic", "fix-issue-" + issueNumber);
        task.put("description", query);
        task.put("issue_ref", "#" + issueNumber);
        task.put("status", "pending");
        return task;
    }
}
