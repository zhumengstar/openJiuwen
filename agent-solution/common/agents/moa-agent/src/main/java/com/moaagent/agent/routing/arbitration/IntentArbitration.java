/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.arbitration;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;

import java.util.List;

/**
 * 定义召回候选的仲裁接口及仲裁结果。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface IntentArbitration {
    /**
     * 从召回候选中筛选相关业务，不得产生候选列表外的能力。
     *
     * @param input 本次用户请求及已展示的服务带出上下文
     * @param candidates 按展示顺序排列的候选列表
     * @return 原候选列表从 1 开始的序号，按选择顺序排列且不得重复；空列表表示无匹配。
     * 自定义实现可返回全部候选序号，超过三项时保留候选进入慢路径，不进行快路径选择。
     * @throws Exception 执行所述操作失败时抛出
     */
    List<Integer> select(RoutingAnalysisInput input, List<CandidateCard> candidates) throws Exception;
}
