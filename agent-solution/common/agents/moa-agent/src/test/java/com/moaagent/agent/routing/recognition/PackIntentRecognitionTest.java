/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.recognition;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.discovery.CandidatePack;

import org.junit.jupiter.api.Test;

/**
 * 验证基于能力目录的默认意图召回。
 *
 * @since 0.1.0
 */
class PackIntentRecognitionTest {
    private final CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");

    @Test
    void recallsFromCandidatePackWithoutExternalService() {
        var recall = new PackIntentRecognition(pack);

        assertThat(recall.recognize(new RoutingAnalysisInput("查一下容量", java.util.Map.of()),
                null)).extracting("intent")
                .contains("查询工作区容量");
    }

    @Test
    void returnsNoCandidateForUnmatchedInput() {
        assertThat(new PackIntentRecognition(pack).recognize(new RoutingAnalysisInput("完全无关的内容",
                java.util.Map.of()), null)).isEmpty();
    }
}
