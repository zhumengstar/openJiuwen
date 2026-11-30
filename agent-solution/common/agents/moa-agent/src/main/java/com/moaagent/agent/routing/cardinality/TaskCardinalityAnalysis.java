/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.cardinality;

import com.moaagent.agent.routing.context.RoutingAnalysisInput;

/**
 * 定义请求任务数量的分析接口，支持外部服务和模型实现。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface TaskCardinalityAnalysis {
    /**
     * 判断请求包含单任务、多任务或无法确定的任务数。
     *
     * @param input 本次用户请求及已展示的服务带出上下文
     * @return 判断请求包含单任务、多任务或无法确定的任务数
     */
    TaskCardinality classify(RoutingAnalysisInput input);
}
