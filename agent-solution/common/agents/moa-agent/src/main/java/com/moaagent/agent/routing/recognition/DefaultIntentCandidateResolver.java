/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.recognition;

import com.moaagent.agent.discovery.CandidateCard;

import java.util.List;

/**
 * 优先匹配目录中的适配器和细化意图，未匹配时构造动态候选。
 *
 * @since 0.1.0
 */
public class DefaultIntentCandidateResolver implements IntentCandidateResolver {
    @Override
    public List<CandidateCard> resolve(RecalledIntent intent, CandidateResolutionContext context) {
        CandidateCard candidate = context.catalog().cards().stream()
                .filter(known -> known.adapter().equals(intent.adapter()) && known.intent().equals(intent.intentName()))
                .findFirst().orElseGet(() -> new CandidateCard(CandidateCard.dynamicId(intent.adapter(), intent
                        .intentName()),
                        intent.name(), intent.description(), List.of(context.query()), List.of(intent.intentName()),
                        intent.adapter(), intent.intentName(), CandidateCard.Risk.HIGH, null));
        return List.of(candidate);
    }
}
