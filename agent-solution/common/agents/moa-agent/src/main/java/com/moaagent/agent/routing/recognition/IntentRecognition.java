/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.recognition;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.List;

/**
 * 根据用户输入和会话上下文识别意图候选。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface IntentRecognition {
    /**
     * 根据当前输入与会话上下文返回意图候选列表。
     *
     * @param input 本次识别使用的用户输入及服务带出上下文
     * @param session 显式提供的业务会话，供实现读取历史或元数据；无需读取线程本地会话
     * @return 识别得到的有序候选列表；无匹配时为空列表
     */
    List<CandidateCard> recognize(RoutingAnalysisInput input, AgentSessionApi session);
}
