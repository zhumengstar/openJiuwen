/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.recognition;

import com.moaagent.agent.discovery.CandidateCard;

import java.util.List;

/**
 * 定义召回意图到候选能力的映射扩展点，支持业务接管默认解析。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface IntentCandidateResolver {
    /**
     * 将召回结果映射为部署授权的能力候选。
     *
     * @param intent 目标工作流细化意图
     * @param context 本次调用及配置绑定上下文
     * @return 将召回结果映射为部署授权的能力候选
     */
    List<CandidateCard> resolve(RecalledIntent intent, CandidateResolutionContext context);
}
