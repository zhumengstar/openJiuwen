/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction.narration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.RailTestSupport.RecordingSession;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 验证路由的并行分析与后续仲裁分别使用真实耗时区间，快路径结果不受展示影响。
 *
 * @since 0.1.0
 */
class NarrationRoutingTest {
    @Test
    void analysisAndArbitrationEmitWhileCallsAreStillWaiting() {
        var session = new RecordingSession();
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        try (var progress = new ProgressNarrationCoordinator(context -> Optional.of(NarrationPlan.sentences(
                List.of("等。"), Duration.ofSeconds(2), 1)),
                new NarrationSettings(true, 8, Duration.ofSeconds(5)));
                var router = new IntentRouter(new IntentRouter.Services((query, scope) -> {
                    awaitStage(session, "routing.analysis");
                    return java.util.List.copyOf(pack.cards().subList(0, 2));
                }, query -> TaskCardinality.SINGLE, (query, candidates) -> {
                    awaitStage(session, "routing.arbitration");
                    return List.of(1);
                }), pack, Duration.ofSeconds(3), Duration.ofSeconds(3), progress)) {
            var decision = router.route("query", "", session);
            assertThat(decision.fast()).isTrue();
            assertThat(decision.candidates()).containsExactly(pack.cards().get(0));
            assertThat(RailTestSupport.eventNames(session))
                    .containsExactly("think_chunk", "think_end", "think_chunk", "think_end");
        }
    }

    private static void awaitStage(RecordingSession session, String stage) {
        await().atMost(Duration.ofSeconds(2)).until(() -> session.streams.stream().anyMatch(event -> {
            var payload = RailTestSupport.mapValue(event.getPayload());
            return "think_chunk".equals(payload.get("event"));
        }));
    }
}
