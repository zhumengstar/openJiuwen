/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * SkillBoundaryRailTest
 *
 * @since 2026-10-06
 */
class SkillBoundaryRailTest {
    private AgentSessionApi session;

    @Test
    void acceptedExchangeIsProjectedIntoSkillModelCallOnlyOnce() {
        var child = AgentSessions.create("skill-projection-" + java.util.UUID.randomUUID(), Map.of(
                IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV, Map.of("sourceAgent", "support-l2",
                        "displayedText", "Check the latest capacity?", "reply", "yes")),
                AgentCard.builder().id("support-skill").build(), List.of());
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new UserMessage("skill history"), new UserMessage("execute capacity query")))).build();
        ModelContext history = mock(ModelContext.class);
        var ctx = AgentCallbackContext.builder().session(child).inputs(inputs).context(history).build();
        var rail = new SkillBoundaryRail();
        rail.beforeModelCall(ctx);
        assertThat(inputs.getMessages()).hasSize(4);
        assertThat(inputs.getMessages().get(0)).isInstanceOf(UserMessage.class);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .contains("Check the latest capacity?");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(2)).getContentAsString())
                .isEqualTo("yes");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(3)).getContentAsString())
                .isEqualTo("execute capacity query");
        rail.beforeModelCall(ctx);
        assertThat(inputs.getMessages()).hasSize(4);
        verifyNoInteractions(history);
    }

    @Test
    void laterSkillTurnKeepsExchangeNextToOriginalDelegation() {
        var child = AgentSessions.create("skill-multiturn-" + java.util.UUID.randomUUID(), Map.of(
                IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV, Map.of("displayedText", "查最新容量吗？", "reply", "好的")),
                AgentCard.builder().id("support-skill").build(), List.of());
        var state = new SkillSession();
        state.setQuery("查询配额容量");
        state.save(child);
        var launch = Json.write(Map.of("protocol", "native_skill_v1", "query", "查询配额容量"));
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new UserMessage(launch), new AssistantMessage("请补充工作区"), new UserMessage("工作区W1234")))).build();

        new SkillBoundaryRail().beforeModelCall(AgentCallbackContext.builder().session(child).inputs(inputs).build());

        assertThat(inputs.getMessages()).hasSize(5);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(0)).getContentAsString())
                .contains("查最新容量吗？");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .isEqualTo("好的");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(2)).getContentAsString())
                .isEqualTo(launch);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(3)).getContentAsString())
                .isEqualTo("请补充工作区");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(4)).getContentAsString())
                .isEqualTo("工作区W1234");
    }

    @Test
    void skillWithoutExchangeDoesNotInventHistory() {
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(new UserMessage("new task")))).build();
        new SkillBoundaryRail().beforeModelCall(AgentCallbackContext.builder().session(session)
                .inputs(inputs).build());
        assertThat(inputs.getMessages()).hasSize(1);
    }

    @BeforeEach
    void setup() {
        session = AgentSessions.create("boundary-" + java.util.UUID.randomUUID(), Map.of(),
                AgentCard.builder().id("boundary").build(), java.util.List.of());
        SkillSession state = new SkillSession();
        state.setExecutionId("execution");
        state.setParentId("parent");
        state.save(session);
    }

    @Test
    void nonTerminalSkillCompletesWithTheModelText() {
        var message = new AssistantMessage("说明型 Skill 的最终答复");
        var ctx = RailTestSupport.modelCallCtx(session, message);
        new SkillBoundaryRail(Map.of()).afterModelCall(ctx);

        SkillSession state = SkillSession.load(session).orElseThrow();
        assertThat(state.getState()).isEqualTo("COMPLETED");
        assertThat(state.getOutcome()).containsEntry("success", true)
                .containsEntry("completion_reason", "natural_end")
                .containsEntry("output", "说明型 Skill 的最终答复");
        assertThat(message.getContent()).isEqualTo("");
        assertThat(ctx.consumeForceFinish().getResult()).containsEntry("output", "说明型 Skill 的最终答复");
    }

    @Test
    void naturalJsonTextIsReturnedVerbatimWithoutUnwrappingBusinessFields() {
        String text = " {\n  \"output\": \"业务字段\", \"success\": false\n} ";
        var ctx = RailTestSupport.modelCallCtx(session, new AssistantMessage(text));
        new SkillBoundaryRail(Map.of()).afterModelCall(ctx);

        assertThat(ctx.consumeForceFinish().getResult()).containsEntry("output", text);
        assertThat(SkillSession.load(session).orElseThrow().getOutcome())
                .containsEntry("protocol", "native_skill_v1").containsEntry("output", text)
                .containsEntry("success", true);
    }

    @Test
    void terminalSkillStillRejectsNaturalModelEnd() {
        var message = new AssistantMessage("未经业务验证的答复");
        var ctx = RailTestSupport.modelCallCtx(session, message);
        new SkillBoundaryRail(Map.of("reserve", operation(true))).afterModelCall(ctx);

        SkillSession state = SkillSession.load(session).orElseThrow();
        assertThat(state.getState()).isEqualTo("FAILED");
        assertThat(state.getOutcome()).containsEntry("error", "MODEL_ENDED_WITHOUT_VERIFIED_RESULT");
        assertThat(Json.write(ctx.consumeForceFinish().getResult())).contains("MODEL_ENDED_WITHOUT_VERIFIED_RESULT");
    }

    @Test
    void nonTerminalOperationsDoNotRequireExecutionForNaturalAnswers() {
        String answer = "这是业务规则说明，无需发起办理。";
        var ctx = RailTestSupport.modelCallCtx(session, new AssistantMessage(answer));
        new SkillBoundaryRail(Map.of("read", operation(false))).afterModelCall(ctx);

        assertThat(SkillSession.load(session).orElseThrow().getOutcome())
                .containsEntry("success", true).containsEntry("completion_reason", "natural_end")
                .doesNotContainKey("completed_operations");
        assertThat(ctx.consumeForceFinish().getResult()).containsEntry("output", answer);
    }

    @Test
    void emptyModelEndWithoutTextOrReceiptsStillFails() {
        var ctx = RailTestSupport.modelCallCtx(session, new AssistantMessage(""));
        new SkillBoundaryRail(Map.of("read", operation(false))).afterModelCall(ctx);

        assertThat(SkillSession.load(session).orElseThrow().getOutcome())
                .containsEntry("success", false).containsEntry("error", "MODEL_ENDED_WITHOUT_VERIFIED_RESULT");
    }

    @Test
    void naturalEndKeepsOrderedReceiptsIncludingRepeatedSteps() {
        var state = SkillSession.load(session).orElseThrow();
        state.setRevision(3);
        state.getResults().put("read", Map.of("private_payload", "SECRET_BACKEND_DATA"));
        for (int version : List.of(3, 1, 2)) {
            state.getReceipts().put("read-" + version, Map.of("response", Map.of("success", true,
                    "operation", "read", "version", version, "result_ref", "read@" + version, "summary", Map.of())));
        }
        state.getReceipts().put("confirm", Map.of("response", Map.of("approved", true)));
        state.save(session);
        var ctx = RailTestSupport.modelCallCtx(session, new AssistantMessage(""));
        new SkillBoundaryRail(Map.of("read", operation(false))).afterModelCall(ctx);

        var outcome = SkillSession.load(session).orElseThrow().getOutcome();
        assertThat(outcome).containsEntry("success", true).containsEntry("status", "completed")
                .containsEntry("completion_reason", "natural_end");
        assertThat(Json.object(outcome.get("data"))).containsEntry("result_ref", "read@3");
        assertThat(assertInstanceOf(List.class, outcome.get("completed_operations")))
                .extracting(receipt -> Json.object(receipt).get("result_ref"))
                .containsExactly("read@1", "read@2", "read@3");
        var output = Json.object(ctx.consumeForceFinish().getResult().get("output"));
        assertThat(output).containsOnlyKeys("completed_operations");
        assertThat(assertInstanceOf(List.class, output.get("completed_operations")))
                .hasSize(3).allSatisfy(receipt -> assertThat(Json.object(receipt))
                        .containsOnlyKeys("operation", "summary").containsEntry("operation", "read"));
        assertThat(Json.write(output)).doesNotContain("SECRET_BACKEND_DATA", "approved", "native_skill_v1",
                "result_ref", "completion_reason", "version");
    }

    @Test
    void businessNaturalTextRemainsVerbatimAlongsideInternalReceipts() {
        var state = SkillSession.load(session).orElseThrow();
        state.setRevision(1);
        state.getReceipts().put("read", Map.of("response", Map.of("success", true,
                "operation", "read", "version", 1, "result_ref", "read@1", "summary", Map.of())));
        state.save(session);
        String text = " {\n  \"message\": \"业务自然文本\"\n} ";
        var ctx = RailTestSupport.modelCallCtx(session, new AssistantMessage(text));
        new SkillBoundaryRail(Map.of("read", operation(false))).afterModelCall(ctx);

        assertThat(ctx.consumeForceFinish().getResult()).containsEntry("output", text);
        var outcome = SkillSession.load(session).orElseThrow().getOutcome();
        assertThat(outcome).containsEntry("success", true).containsEntry("completion_reason", "natural_end")
                .containsKey("completed_operations");
        assertThat(Json.object(outcome.get("data"))).containsEntry("result_ref", "read@1");
    }

    @Test
    void naturalEndCannotBypassOutstandingApproval() {
        var state = SkillSession.load(session).orElseThrow();
        state.getApprovals().put("pending:approval", "unresolved");
        state.save(session);
        var ctx = RailTestSupport.modelCallCtx(session, new AssistantMessage("提前结束"));
        new SkillBoundaryRail(Map.of("read", operation(false))).afterModelCall(ctx);

        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("FAILED");
    }

    @Test
    void nonTerminalSkillCannotBypassPendingBusinessWork() {
        SkillSession state = SkillSession.load(session).orElseThrow();
        state.getPending().put("call", Map.of("operation", "remote"));
        state.save(session);
        var ctx = RailTestSupport.modelCallCtx(session, new AssistantMessage("提前结束"));
        new SkillBoundaryRail(Map.of()).afterModelCall(ctx);

        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("FAILED");
    }

    @Test
    void nonTerminalSkillDoesNotAuthorizeExplicitCompletionTool() {
        var ctx = RailTestSupport.toolCallCtx(session, "skill_complete", Map.of("operation", "read"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new SkillBoundaryRail(Map.of()).beforeToolCall(ctx))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static SkillOperation operation(boolean terminal) {
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of(), "required", java.util.List.of(),
                "additionalProperties", false);
        return new SkillOperation(SkillOperation.Type.SCRIPT, "reserve", null, null, null, null, "reserve.py", schema,
                schema, Map.of(), false, terminal, 1);
    }
}
