/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.recognition;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CandidateRecall;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.support.LogFields;
import com.openjiuwen.core.session.AgentSessionApi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

/**
 * 基于部署候选目录的默认本地识别，只匹配候选，不判定带出回复的接受或拒绝。
 *
 * @since 0.1.0
 */
public class PackIntentRecognition implements IntentRecognition {
    private static final Logger LOGGER = LoggerFactory.getLogger(PackIntentRecognition.class);

    private final CandidatePack pack;

    public PackIntentRecognition(CandidatePack pack) {
        this.pack = Objects.requireNonNull(pack, "pack");
    }

    @Override
    public List<CandidateCard> recognize(RoutingAnalysisInput input, AgentSessionApi session) {
        String query = input.query();
        long started = System.nanoTime();
        List<CandidateCard> candidates = CandidateRecall.recall(pack.cards(),
                query, pack.cards().size()).stream()
                .map(CandidateRecall.ScoredCandidate::card).toList();
        LOGGER.info("[MOA-MATCH] session={} source=pack rawCount={} candidateCount={} matches={} elapsedMs={}",
                LogFields.session(session), pack.cards().size(), candidates.size(), LogFields.candidates(candidates),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return java.util.List.copyOf(candidates);
    }
}
