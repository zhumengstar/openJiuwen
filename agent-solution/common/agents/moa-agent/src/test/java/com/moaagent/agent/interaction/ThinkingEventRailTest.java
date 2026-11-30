/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.support.RailTestSupport;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 验证 ThinkingEventRail 的行为及回归场景。
 *
 * @since 0.1.0
 */
class ThinkingEventRailTest {
    private final ThinkingEventRail rail = new ThinkingEventRail();
    private final RailTestSupport.RecordingSession session = new RailTestSupport.RecordingSession();

    @Test
    void emitsThinkPairFromReasoningOnToolTurn() {
        AssistantMessage msg = new AssistantMessage();
        msg.setReasoningContent("先规划任务清单");
        msg.setToolCalls(List.of(new ToolCall("c1", "function", "todo_create", "{}", null)));

        rail.afterModelCall(RailTestSupport.modelCallCtx(session, msg));

        assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
        assertThat(RailTestSupport.payloadAt(session, 0).get("content")).isEqualTo("先规划任务清单");
    }

    @Test
    void fallsBackToContentAndEmitsFinalAnswerOnStopTurn() {
        AssistantMessage msg = new AssistantMessage("这是答复");
        msg.setFinishReason("stop");

        rail.afterModelCall(RailTestSupport.modelCallCtx(session, msg));

        assertThat(RailTestSupport.eventNames(session)).containsExactly(
                "think_chunk", "think_end", "final_answer_chunk");
        assertThat(RailTestSupport.payloadAt(session, 0).get("content")).isEqualTo("这是答复");
        assertThat(RailTestSupport.payloadAt(session, 2).get("content")).isEqualTo("这是答复");
    }

    @Test
    void toolTurnWithoutReasoningOrContentEmitsNothing() {
        AssistantMessage msg = new AssistantMessage();
        msg.setToolCalls(List.of(new ToolCall("c1", "function", "find_intent", "{}", null)));

        rail.afterModelCall(RailTestSupport.modelCallCtx(session, msg));

        assertThat(RailTestSupport.eventNames(session)).isEmpty();
    }

    @Test
    void stageToolTextAndReasoningNeverBecomeAnotherConfirmation() {
        for (String tool : com.moaagent.agent.planning.StagePlanningRail.TOOLS) {
            session.streams.clear();
            AssistantMessage message = new AssistantMessage("最终规划已冻结，请确认执行分配工时");
            message.setReasoningContent("需要再次向用户确认");
            message.setToolCalls(List.of(new ToolCall("stage-call", "function", tool, "{}", null)));
            rail.afterModelCall(RailTestSupport.modelCallCtx(session, message));
            assertThat(RailTestSupport.eventNames(session)).isEmpty();
        }
    }

    @Test
    void activePlanHidesEarlyFinalAnswerInAnyRailOrder() {
        RailTestSupport.RecordingSession active = new RailTestSupport.RecordingSession() {
            @Override
            public Object getState(String key) {
                return com.moaagent.agent.planning.StagePlanningRail.STATE_KEY.equals(key)
                        ? "{\"phase\":\"CONFIRMING\",\"pendingCall\":\"confirm\"}" : null;
            }
        };
        AssistantMessage message = new AssistantMessage("请再确认执行");
        message.setFinishReason("stop");
        rail.afterModelCall(RailTestSupport.modelCallCtx(active, message));
        assertThat(RailTestSupport.eventNames(active)).isEmpty();
    }

    @Test
    void finalAnswerRequiresStopFinishReason() {
        AssistantMessage msg = new AssistantMessage("普通文本轮，finishReason 未置");

        rail.afterModelCall(RailTestSupport.modelCallCtx(session, msg));

        assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
    }

    @Test
    void modelExceptionAfterClosedPairAddsNoDanglingEnd() {
        AssistantMessage msg = new AssistantMessage();
        msg.setReasoningContent("第一轮思考");
        msg.setToolCalls(List.of(new ToolCall("c1", "function", "todo_create", "{}", null)));
        rail.afterModelCall(RailTestSupport.modelCallCtx(session, msg));

        rail.onModelException(RailTestSupport.plainCtx(session));

        // pair 原子发射下补偿是防御路径：已闭合则无追加 think_end
        assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
    }

    @Test
    void modelExceptionAfterEmitFailureClosesDanglingThink() {
        // think_chunk 发射失败（EventEmitters 只吞 BaseError|IllegalStateException，
        // RuntimeException 上抛）→ thinkOpen 残留 true → onModelException 补 think_end
        RailTestSupport.RecordingSession failing = new RailTestSupport.RecordingSession() {
            @Override
            public void writeStream(Object chunk) {
                throw new UnsupportedOperationException("stream broken");
            }
        };
        AssistantMessage msg = new AssistantMessage();
        msg.setReasoningContent("会中断的思考");
        msg.setToolCalls(List.of(new ToolCall("c1", "function", "todo_create", "{}", null)));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> rail.afterModelCall(RailTestSupport.modelCallCtx(failing, msg)))
                .isInstanceOf(RuntimeException.class);

        // 补偿 emit 在同一失败会话上仍会抛出（writeStream 持续故障）——
        // 用只抛一次的会话钉补偿的正向路径：think_chunk 失败 → think_end 成功落流
        RailTestSupport.RecordingSession failOnce = new RailTestSupport.RecordingSession() {
            private int calls;

            @Override
            public void writeStream(Object chunk) {
                if (calls++ == 0) {
                    throw new UnsupportedOperationException("stream broken once");
                }
                super.writeStream(chunk);
            }
        };
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> rail.afterModelCall(RailTestSupport.modelCallCtx(failOnce, msg)))
                .isInstanceOf(RuntimeException.class);
        rail.onModelException(RailTestSupport.plainCtx(failOnce));
        assertThat(RailTestSupport.eventNames(failOnce)).containsExactly("think_end");
        // 同一 rail 实例上其它会话不受残留状态影响
        AssistantMessage next = new AssistantMessage();
        next.setReasoningContent("下一会话思考");
        next.setToolCalls(List.of(new ToolCall("c2", "function", "todo_list", "{}", null)));
        rail.afterModelCall(RailTestSupport.modelCallCtx(session, next));
        assertThat(RailTestSupport.eventNames(session)).containsExactly("think_chunk", "think_end");
    }
}
