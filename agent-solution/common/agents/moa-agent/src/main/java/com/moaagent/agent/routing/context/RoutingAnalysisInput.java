/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.context;

import com.openjiuwen.core.session.AgentSessionApi;

import java.util.Map;

/**
 * 为意图识别、任务数判断、意图仲裁及规划能力召回提供统一的用户输入及服务带出快照。
 *
 * @param query 当前用户原始输入
 * @param serviceLeadOut 已展示的服务带出上下文，不表示执行授权
 * @since 0.1.0
 */
public record RoutingAnalysisInput(String query, Map<String, Object> serviceLeadOut) {
    public RoutingAnalysisInput {
        query = query == null ? "" : query;
        serviceLeadOut = IntentHandoff.projection(serviceLeadOut);
    }

    public RoutingAnalysisInput(String query) {
        this(query, Map.of());
    }

    /**
     * 从显式提供的会话获取当前请求可见的服务带出快照，不读取线程本地会话。
     *
     * @param query 本次用户输入
     * @param session 本次请求所属会话
     * @return 统一分析输入
     */
    public static RoutingAnalysisInput current(String query, AgentSessionApi session) {
        return new RoutingAnalysisInput(query, IntentHandoff.visibleLeadOut(session, query));
    }

    /**
     * 返回可供模型或外部分类服务读取的公开数据，不包含私有带出指令。
     *
     * @return 用户输入及服务带出的公开投影
     */
    public Map<String, Object> modelData() {
        return Map.of("query", query == null ? "" : query,
                "serviceLeadOut", IntentHandoff.modelProjection(serviceLeadOut));
    }
}
