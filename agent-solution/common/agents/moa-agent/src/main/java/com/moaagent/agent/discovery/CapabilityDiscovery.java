/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.discovery;

import com.moaagent.agent.routing.context.RoutingAnalysisInput;

import java.util.List;

/**
 * 定义按用户请求发现候选能力的接口，并提供本地目录召回实现。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface CapabilityDiscovery {
    /**
     * 在慢路径规划前，按用户原始请求召回相关能力，结果作为本轮规划的候选快照。
     *
     * @param input 用户原始 query 与本轮服务带出快照，不是模型拆分后的子任务文本
     * @param routingCandidates 本轮意图识别、仲裁或交接确定的只读候选，作为召回依据而非执行授权
     * @return 召回与本次请求相关的可执行能力
     */
    List<CandidateCard> recall(RoutingAnalysisInput input, List<CandidateCard> routingCandidates);

    /**
     * 创建从当前部署能力目录中匹配请求的默认召回实现。
     *
     * @param pack 部署授权的候选资源包
     * @return 优先复用本轮路由候选，仅在候选为空时匹配目录的实现
     */
    static CapabilityDiscovery catalog(CandidatePack pack) {
        return (input, routingCandidates) -> {
            if (!routingCandidates.isEmpty()) {
                return List.copyOf(routingCandidates);
            }
            return CandidateRecall.recall(pack.cards(), input.query(), pack.cards().size()).stream()
                    .map(CandidateRecall.ScoredCandidate::card).toList();
        };
    }
}
