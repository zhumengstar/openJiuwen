/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CancellationRail finishes a cancelled run before the model call; DialogueSnapshotRail keeps text turns per session.
 */
class CancellationAndDialogueRailTest {
    private static AgentCallbackContext modelCall(final String sessionId, final List<Object> messages) {
        return AgentCallbackContext.builder()
                .session(sessionId == null ? null : new AgentSession(sessionId, Map.of(), null))
                .inputs(ModelCallInputs.builder().messages(messages).build())
                .extra(new HashMap<>()).build();
    }

    @Test
    void cancelledCallerFinishesRunInsteadOfCallingModel() {
        AtomicBoolean isCancelled = new AtomicBoolean(false);
        CancellationRail rail = new CancellationRail(isCancelled::get);
        AgentCallbackContext running = modelCall("s-cancel", new ArrayList<>());
        AgentCallbackContext cancelled = modelCall("s-cancel", new ArrayList<>());

        rail.beforeModelCall(running);
        isCancelled.set(true);
        rail.beforeModelCall(cancelled);

        assertThat(running.hasForceFinishRequest()).isFalse();
        assertThat(cancelled.hasForceFinishRequest()).isTrue();
        assertThat(cancelled.getForceFinishRequest().getResult())
                .containsEntry("output", CancellationRail.CANCELLED_OUTPUT);
    }

    @Test
    void snapshotKeepsUserAndAssistantTextPerSession() {
        DialogueSnapshotRail rail = new DialogueSnapshotRail();
        List<Object> messages = new ArrayList<>(List.of(new SystemMessage("system prompt"),
                new UserMessage("问题 Q1"), new AssistantMessage("回答 A1"), new ToolMessage("tool out", "c1"),
                new AssistantMessage(""), new UserMessage("问题 Q2")));

        rail.beforeModelCall(modelCall("s-snap-1", messages));
        rail.beforeModelCall(modelCall("s-snap-2", new ArrayList<>(List.of(new UserMessage("别的会话")))));

        List<BaseMessage> latest = DialogueSnapshotRail.latest("s-snap-1");
        assertThat(latest).extracting(BaseMessage::getRole).containsExactly("user", "assistant", "user");
        assertThat(latest).extracting(BaseMessage::getContentAsString).containsExactly("问题 Q1", "回答 A1", "问题 Q2");
        assertThat(DialogueSnapshotRail.latest("s-snap-2")).hasSize(1);
        assertThat(DialogueSnapshotRail.latest("no-such-session")).isEmpty();
        assertThat(DialogueSnapshotRail.latest(null)).isEmpty();
    }

    @Test
    void snapshotKeepsOnlyRecentTurnsAndIgnoresCallsWithoutSession() {
        DialogueSnapshotRail rail = new DialogueSnapshotRail();
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < DialogueSnapshotRail.MAX_MESSAGES + 5; i++) {
            many.add(new UserMessage("turn " + i));
        }

        rail.beforeModelCall(modelCall("s-snap-many", many));
        rail.beforeModelCall(modelCall(null, new ArrayList<>(List.of(new UserMessage("x")))));

        List<BaseMessage> latest = DialogueSnapshotRail.latest("s-snap-many");
        assertThat(latest).hasSize(DialogueSnapshotRail.MAX_MESSAGES);
        assertThat(latest.get(0).getContentAsString()).isEqualTo("turn 5");
    }
}
