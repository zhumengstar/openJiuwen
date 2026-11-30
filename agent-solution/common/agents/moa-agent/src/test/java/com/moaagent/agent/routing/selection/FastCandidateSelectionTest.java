/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.selection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.interaction.CandidateSelection;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.support.IntentTestSession;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证 FastCandidateSelection 的行为及回归场景。
 *
 * @since 0.1.0
 */
class FastCandidateSelectionTest {
    private final List<CandidateCard> cards = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards();

    @Test
    void threeChoicesPersistOrderRequestCredentialAcrossSessionReload() {
        Map<String, Object> storage = new HashMap<>();
        var session = new IntentTestSession("selection", storage);
        StagePlan plan = new StagePlan();
        plan.setRequest("办理业务");
        plan.setRecalled(List.of(cards.get(3), cards.get(1), cards.get(0)));
        StagePlanningRail.save(session, plan);
        var question = FastCandidateSelection.start(session);
        var restored = StagePlanningRail.load(new IntentTestSession("selection", storage));
        assertThat(restored.getPhase()).isEqualTo(StagePlan.Phase.SELECTING);
        assertThat(restored.getRequest()).isEqualTo(plan.getRequest());
        assertThat(restored.getTodos()).isEmpty();
        assertThat(restored.getFormal()).isFalse();
        assertThat(restored.getPendingCall()).isEqualTo(question.getExtraFields().get("interrupt_id"));
        assertThat(FastCandidateSelection.question(restored).getQuestions()).isEqualTo(question.getQuestions());
        assertThat(CandidateSelection.resolve(restored.getRecalled(), Map.of("answers", Map.of("choice", "3")))
                .orElseThrow().id())
                .isEqualTo(cards.get(0).id());
        assertThat(CandidateSelection.options(restored.getRecalled())).extracting(option -> option.get("value"))
                .containsExactly("1", "2", "3");
        assertThatThrownBy(() -> FastCandidateSelection.start(session)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void ambiguousNamesAndInvalidSelectionsNeverChooseFirst() {
        List<CandidateCard> duplicates = List.of(
                new CandidateCard("one", "同名服务", "第一项说明", List.of(), List.of(), "a", "i1", CandidateCard
                        .Risk.LOW, null),
                new CandidateCard("two", "同名服务", "第二项说明", List.of(), List.of(), "b", "i2", CandidateCard
                        .Risk.LOW, null));
        for (Object input : List.of("同名服务", "0", "3", "确认执行", "好的", "ok", Map.of("answer", "unknown"))) {
            assertThat(CandidateSelection.resolve(duplicates, input)).isEmpty();
        }
        assertThat(CandidateSelection.resolve(duplicates, Map.of("answer", 2))).containsSame(duplicates.get(1));
        assertThat(CandidateSelection.resolve(duplicates, "one")).containsSame(duplicates.get(0));
    }

    @Test
    void selectionAnswerUnpacksNativeA2aRequestEnvelope() {
        assertThat(CandidateSelection.answer("{\"query\":\"确认\",\"intent\":\"\"}"))
                .isEqualTo("确认");
        assertThat(CandidateSelection.resolve(cards,
                "{\"query\":\"1\",\"intent\":\"\"}"))
                .containsSame(cards.get(0));
    }

    @Test
    void selectionIsUnavailableWithoutAnEligibleShortlist() {
        for (int count : new int[] {0, 1, 4}) {
            var session = new IntentTestSession("invalid-" + count);
            StagePlan plan = new StagePlan();
            plan.setRecalled(cards.subList(0, count));
            StagePlanningRail.save(session, plan);
            assertThatThrownBy(() -> FastCandidateSelection.start(session)).isInstanceOf(IllegalStateException.class);
            assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.EMPTY);
        }
    }
}
