/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateRecall.ScoredCandidate;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 验证 CandidateRecall 的行为及回归场景。
 *
 * @since 0.1.0
 */
class CandidateRecallTest {
    private static final CandidateCard CAPACITY = new CandidateCard("cap.workspace.capacity.query",
            "查询工作区容量", "查询容量", List.of("查一下容量"), List.of("容量", "可用空间"),
            "versatile-workspace", "查询工作区容量", CandidateCard.Risk.LOW, null);
    private static final CandidateCard ONSITE_CANCEL = new CandidateCard("cap.conference.cancel",
            "现场会议取消", "现场会议取消", List.of("我要取消现场会议"), List.of("取消", "取消现场会议"),
            "versatile-workspace", "现场会议取消", CandidateCard.Risk.HIGH, null);
    private static final CandidateCard EVENT_CANCEL = new CandidateCard("cap.event.cancel",
            "活动取消", "活动取消", List.of("我要取消活动"), List.of("取消", "活动"),
            "versatile-workspace", "活动取消", CandidateCard.Risk.HIGH, null);

    @Test
    void exactUtteranceScoresOne() {
        List<ScoredCandidate> hits =
                CandidateRecall.recall(List.of(CAPACITY, ONSITE_CANCEL), "查一下容量", 5);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).card().id()).isEqualTo("cap.workspace.capacity.query");
        assertThat(hits.get(0).score()).isEqualTo(1.0);
    }

    @Test
    void catalogPreservesResolvedCandidatesForContextDependentReplies() {
        var discovery = CapabilityDiscovery.catalog(new CandidatePack(List.of(CAPACITY, ONSITE_CANCEL)));
        var dynamic = new CandidateCard("cap.external", "外部业务", "", List.of(), List.of(),
                "external-agent", "external-intent", CandidateCard.Risk.HIGH, null);
        assertThat(discovery.recall(new RoutingAnalysisInput("好的"), List.of(CAPACITY, dynamic)))
                .containsExactly(CAPACITY, dynamic);
        assertThat(discovery.recall(new RoutingAnalysisInput("好的"), List.of())).isEmpty();
    }

    @Test
    void catalogDoesNotRestoreCandidatesExcludedByRouting() {
        var discovery = CapabilityDiscovery.catalog(new CandidatePack(List.of(CAPACITY, ONSITE_CANCEL)));
        var resolved = new CandidateCard(CAPACITY.id(), "业务解析的容量能力", "", List.of(), List.of(),
                "business-workspace", "capacity", CandidateCard.Risk.HIGH, null);
        assertThat(discovery.recall(new RoutingAnalysisInput("查一下容量，再取消现场会议"), List.of(resolved)))
                .containsExactly(resolved);
        assertThat(discovery.recall(new RoutingAnalysisInput("查一下容量，再取消现场会议"), List.of()))
                .containsExactlyInAnyOrder(CAPACITY, ONSITE_CANCEL);
    }

    @Test
    void customDiscoveryRemainsAuthoritativeForPlanning() {
        CapabilityDiscovery discovery = (input, candidates) -> {
            assertThat(input.query()).isEqualTo("好的");
            assertThat(input.serviceLeadOut()).containsEntry("displayedText", "需要查容量吗？");
            assertThat(candidates).containsExactly(CAPACITY);
            return List.of();
        };
        assertThat(discovery.recall(new RoutingAnalysisInput("好的", Map.of("displayedText", "需要查容量吗？")),
                List.of(CAPACITY))).isEmpty();
    }

    @Test
    void ambiguousQueryRecallsBothCancelCardsWithStableTieOrder() {
        List<ScoredCandidate> hits =
                CandidateRecall.recall(List.of(CAPACITY, ONSITE_CANCEL, EVENT_CANCEL), "取消", 5);
        assertThat(hits).extracting(s -> s.card().id())
                .containsExactly("cap.conference.cancel", "cap.event.cancel");
        assertThat(hits.get(0).score()).isEqualTo(1.0);
        assertThat(hits.get(1).score()).isEqualTo(1.0);
    }

    @Test
    void topKTruncates() {
        List<ScoredCandidate> hits =
                CandidateRecall.recall(List.of(ONSITE_CANCEL, EVENT_CANCEL), "取消", 1);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).card().id()).isEqualTo("cap.conference.cancel");
    }

    @Test
    void zeroScoreDroppedAndBlankQueryReturnsEmpty() {
        assertThat(CandidateRecall.recall(List.of(CAPACITY), "分配工时", 5)).isEmpty();
        assertThat(CandidateRecall.recall(List.of(CAPACITY), "  ", 5)).isEmpty();
        assertThat(CandidateRecall.recall(List.of(CAPACITY), "查容量", 0)).isEmpty();
    }

    @Test
    void normalizationTrimsAndLowercases() {
        List<ScoredCandidate> hits = CandidateRecall.recall(List.of(CAPACITY), "  查一下容量  ", 5);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).score()).isEqualTo(1.0);
    }

    @Test
    @ResourceLock(Resources.LOCALE)
    void normalizationDoesNotDependOnDefaultLocale() {
        Locale previous = Locale.getDefault();
        Locale previousDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        Locale previousFormat = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertThat(CandidateRecall.normalize("  INTENT  ")).isEqualTo("intent");
            CandidateCard candidate = new CandidateCard("cap.intent", "Intent", "Intent query",
                    List.of("INTENT"), List.of("INTENT"), "test-adapter", "intent",
                    CandidateCard.Risk.LOW, null);
            assertThat(CandidateRecall.recall(List.of(candidate), "intent", 1))
                    .extracting(hit -> hit.card().id()).containsExactly("cap.intent");
        } finally {
            Locale.setDefault(previous);
            Locale.setDefault(Locale.Category.DISPLAY, previousDisplay);
            Locale.setDefault(Locale.Category.FORMAT, previousFormat);
        }
    }
}
