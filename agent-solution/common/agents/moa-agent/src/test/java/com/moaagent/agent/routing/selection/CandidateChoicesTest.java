/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.selection;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.support.IntentTestSession;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 验证 CandidateChoices 的行为及回归场景。
 *
 * @since 0.1.0
 */
class CandidateChoicesTest {
    private final IntentTestSession session = new IntentTestSession("choice-test");
    private final List<CandidateCard> cards = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards();
    private final CandidateCard online = cards.stream()
            .filter(card -> "cap.meeting.online.reschedule".equals(card.id()))
            .findFirst().orElseThrow();
    private final CandidateCard onsite = cards.stream()
            .filter(card -> "cap.meeting.onsite.reschedule".equals(card.id()))
            .findFirst().orElseThrow();

    @Test
    void remembersRoutingChoiceMatchesExplicitResumeOfSameRequest() {
        CandidateChoices.remember(session, "我要改期", online);
        CandidateChoices.remember(session, "我要改期", online);
        assertThat(CandidateChoices.resolve(session, "继续改期", cards)).contains(online);
        assertThat(CandidateChoices.resolve(session, "请接着改期。", cards)).contains(online);
        assertThat(CandidateChoices.resolve(session, "我要改期", cards)).isEmpty();
        assertThat(CandidateChoices.resolve(session, "继续", cards)).isEmpty();
        assertThat(CandidateChoices.resolve(session, "继续现场会议改期", cards)).isEmpty();
        assertThat(CandidateChoices.resolve(session, "继续改期，再分配工时", cards)).isEmpty();
        assertThat(CandidateChoices.resolve(session, "不要继续改期", cards)).isEmpty();
        assertThat(CandidateChoices.resolve(session, "继续查容量", cards)).isEmpty();
        assertThat(CandidateChoices.resolve(new IntentTestSession("another"), "继续改期", cards)).isEmpty();
        assertThat(String.valueOf(session.getState(CandidateChoices.STATE_KEY)))
                .doesNotContain("todoId", "resume", "result", "executionResource");
    }

    @Test
    void missingOrConflictingChoicesNeverSelectRoute() {
        CandidateChoices.remember(session, "我要改期", online);
        assertThat(CandidateChoices.resolve(session, "继续改期", List.of(onsite))).isEmpty();
        CandidateChoices.remember(session, "我要改期", onsite);
        assertThat(CandidateChoices.resolve(session, "继续改期", cards)).isEmpty();
    }
}
