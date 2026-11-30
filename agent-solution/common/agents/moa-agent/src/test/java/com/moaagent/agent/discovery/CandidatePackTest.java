/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 验证 CandidatePack 的行为及回归场景。
 *
 * @since 0.1.0
 */
class CandidatePackTest {
    @Test
    void capacityWorksWithoutOutputsAndReadsLegacyMetadata() throws Exception {
        CandidateCard capacity = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                .filter(card -> "cap.workspace.capacity.query".equals(card.id())).findFirst().orElseThrow();
        assertThat(capacity.outputs()).isEmpty();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(mapper.readValue(mapper.writeValueAsString(capacity), CandidateCard.class)).isEqualTo(capacity);
        assertThatThrownBy(() -> capacity.outputs().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new ResultField("not-a-pointer", ResultField.Type.DECIMAL, "", null))
                .hasMessageContaining("JSON Pointer");
        assertThatThrownBy(() -> new ResultField("/value", null, "", null)).hasMessageContaining("type");
    }

    @Test
    void mainPackMarksCancellationAssignAndReplacementHighRisk() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        assertThat(pack.cards()).hasSize(9);
        assertThat(pack.cards()).filteredOn(card -> card.intent().contains("取消") || card.intent().contains("分配工时")
                || card.intent().contains("改期") || card.intent().contains("时间调整"))
                .hasSize(5).allMatch(card -> card.risk() == CandidateCard.Risk.HIGH);
        assertThat(CandidateRecall.recall(pack.cards(), "取消", pack.cards().size())).hasSize(2);
        assertThat(CandidateRecall.recall(pack.cards(), "查容量", pack.cards().size())).hasSize(1);
    }

    @Test
    void venueCandidateUsesUnifiedWorkflowDefinition() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        assertThat(pack.cards()).noneMatch(card -> "cap.venue.option.query".equals(card.id()));
        CandidateCard venue = pack.cards().stream()
                .filter(card -> "cap.venue.option.reserve".equals(card.id())).findFirst().orElseThrow();
        assertThat(venue.name()).isEqualTo("场地筛选预订");
        assertThat(venue.intent()).isEqualTo("场地筛选预订");
        assertThat(venue.adapter()).isEqualTo("versatile-venue");
        assertThat(venue.risk()).isEqualTo(CandidateCard.Risk.LOW);
        assertThat(venue.utterances()).contains("请推荐安静场地方案", "场地二次筛选预订", "预订场地方案");
    }

    @Test
    void rescheduleChoicesUseOwnDomainAndSupportAmbiguousRecall() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        CandidateCard online = pack.cards().stream().filter(card -> "cap.meeting.online.reschedule".equals(card.id()))
                .findFirst().orElseThrow();
        CandidateCard onsite = pack.cards().stream().filter(card -> "cap.meeting.onsite.reschedule".equals(card.id()))
                .findFirst().orElseThrow();
        assertThat(online.adapter()).isEqualTo("versatile-workspace");
        assertThat(online.intent()).isEqualTo("线上会议改期");
        assertThat(onsite.adapter()).isEqualTo("versatile-onsite");
        assertThat(onsite.intent()).isEqualTo("现场会议时间调整");
        assertThat(onsite.name()).isEqualTo("现场会议改期");
        assertThat(CandidateRecall.recall(pack.cards(), "线上会议改期", 1).get(0).card()).isEqualTo(online);
        assertThat(CandidateRecall.recall(pack.cards(), "现场会议改期", 1).get(0).card()).isEqualTo(onsite);
        assertThat(CandidateRecall.recall(pack.cards(), "我要改期", pack.cards().size()))
                .extracting(scored -> scored.card().id())
                .containsExactlyInAnyOrder(online.id(), onsite.id());
    }

    @Test
    void dynamicIdsAreStableAsciiRouteIdentifiers() {
        String id = CandidateCard.dynamicId("versatile-onsite", "新增现场会议业务");
        assertThat(id).matches("cap\\.dynamic\\.[a-f0-9-]{36}");
        assertThat(CandidateCard.dynamicId("versatile-onsite", "新增现场会议业务")).isEqualTo(id);
        assertThat(CandidateCard.dynamicId("versatile-workspace", "新增现场会议业务")).isNotEqualTo(id);
        assertThat(CandidateCard.dynamicId("versatile-onsite", "另一个现场会议业务")).isNotEqualTo(id);
    }

    @Test
    void catalogRejectsNonAsciiIdsAndDuplicateExecutionRoutes() {
        CandidateCard first = new CandidateCard("cap.first", "同一业务", "", List.of(), List.of(),
                "versatile-workspace", "业务", CandidateCard.Risk.HIGH, null);
        CandidateCard duplicate = new CandidateCard("cap.second", "不同展示名", "", List.of(), List.of(),
                "versatile-workspace", "业务", CandidateCard.Risk.HIGH, null);
        assertThatThrownBy(() -> new CandidatePack(List.of(first, duplicate))).hasMessageContaining("重复候选路由");
        CandidateCard invalid = new CandidateCard("cap.中文", "业务", "", List.of(), List.of(),
                "versatile-workspace", "业务", CandidateCard.Risk.HIGH, null);
        assertThatThrownBy(() -> new CandidatePack(List.of(invalid))).hasMessageContaining("ASCII");
    }

    @Test
    void rejectsMissingOrUnknownRiskInsteadOfSilentlyDefaultingToLow() {
        for (String risk : List.of("", "risk: MEDIUM")) {
            String yaml = """
                    candidates:
                      - id: cap
                        name: cap
                        versatile: {adapter: versatile-workspace, intent: query}
                    """ + "    " + risk;
            assertThatThrownBy(() -> CandidatePack.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets
                    .UTF_8))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsDuplicateIdsAndKeepsCardsImmutable() {
        CandidateCard card = new CandidateCard("cap", "cap", "cap", List.of(), List.of("query"),
                "versatile-workspace", "query", CandidateCard.Risk.LOW, null);
        assertThatThrownBy(() -> new CandidatePack(List.of(card, card))).hasMessageContaining("重复");
        assertThatThrownBy(() -> new CandidatePack(List.of(card)).cards().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
