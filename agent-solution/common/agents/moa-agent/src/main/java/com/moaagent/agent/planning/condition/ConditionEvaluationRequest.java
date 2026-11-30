/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning.condition;

import java.util.List;

/** 冻结条件及其显式依赖的实际结果；不携带历史会话、部署密钥或其他任务结果。 */
public record ConditionEvaluationRequest(String originalRequest, String taskKey, String taskQuery,
        String condition, List<DependencyResult> dependencies) {
    public ConditionEvaluationRequest {
        dependencies = List.copyOf(dependencies);
    }

    public record DependencyResult(String key, String query, String result) {
    }
}
