/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import java.util.stream.Stream;

/**
 * 封装本地智能体执行所需的目标、候选、任务和执行标识。
 *
 * @since 0.1.0
 */
public record LocalExecutionRequest(String agentId, String capability, String query, String intent,
        String todoId, int planRevision, String executionId, String taskDisplayName) {
    public LocalExecutionRequest {
        if (Stream.of(agentId, capability, query, todoId, executionId)
                .anyMatch(value -> value == null || value.isBlank()) || planRevision < 1) {
            throw new IllegalArgumentException("本地执行请求缺少目标、任务内容或执行标识");
        }
        intent = intent == null ? "" : intent;
        taskDisplayName = taskDisplayName == null ? "" : taskDisplayName;
        if (taskDisplayName.length() > 256) {
            throw new IllegalArgumentException("本地执行请求的任务展示名称过长");
        }
    }
}
