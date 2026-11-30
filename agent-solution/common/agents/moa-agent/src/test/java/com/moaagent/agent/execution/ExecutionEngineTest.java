/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.support.InterruptRequests;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 验证 ExecutionEngine 的行为及回归场景。
 *
 * @since 0.1.0
 */
class ExecutionEngineTest {
    @Test
    void agentAndWorkflowSendExecutionKeyWithPlanningIdentityInContext() throws Exception {
        ExecutionEngine engine = new ExecutionEngine(new ExecutionResources(Path.of("target", "execution-test")));
        for (var kind : List.of(CandidateCard.Kind.AGENT, CandidateCard.Kind.WORKFLOW)) {
            var request = engine.dispatch(card(kind), "分配工时100分钟", "session", "todo-1", 1);
            assertThat(request.getExtraFields()).containsEntry("_interrupt_kind", "a2a_delegate")
                    .containsEntry("agentName", "adapter").containsEntry("todoId", "todo-1")
                    .containsEntry("planRevision", 1);
            assertThat(Json.object(request.getMessage())).containsExactlyInAnyOrderEntriesOf(
                    Map.of("query", "分配工时100分钟", "intent", "intent", "idempotencyKey", "session:todo-1"));
        }
    }

    @Test
    void unknownExecutionKindsFailClosedAndExplicitSpiCanBeInstalled() throws Exception {
        ExecutionEngine engine = new ExecutionEngine(new ExecutionResources(Path.of("target", "execution-test")));
        assertThatThrownBy(() -> engine.dispatch(card(CandidateCard.Kind.SKILL), "query", "session", "todo", 1))
                .hasMessageContaining("本地函数调用");
        assertThatThrownBy(() -> engine.prepareLocal(card(CandidateCard.Kind.SKILL), "query", "session", "todo", 1))
                .hasMessageContaining("未安装本地执行器");
        ExecutionEngine extended = new ExecutionEngine(Map.of(CandidateCard.Kind.TOOL,
                (candidate, envelope) -> InterruptRequests.create("custom", Map.of(), Map.of(), "")));
        assertThat(extended.supports(card(CandidateCard.Kind.TOOL))).isTrue();
        assertThat(extended.dispatch(card(CandidateCard.Kind.TOOL), "query", "session", "todo", 1).getMessage())
                .isEqualTo("custom");
    }

    @Test
    void preparedResourceDoesNotAddFieldsToRemoteBusinessMessage() throws Exception {
        var resources = org.mockito.Mockito.mock(ExecutionResources.class);
        var candidate = new CandidateCard("cap", "name", "description", List.of(), List.of(),
                "adapter", "intent", CandidateCard.Risk.LOW,
                new CandidateCard.Resource("https://example.invalid/archive.zip", "0".repeat(64)),
                CandidateCard.Kind.WORKFLOW);
        org.mockito.Mockito.when(resources.prepare(candidate)).thenReturn(Map.of("archive_base64", "bytes"));
        var request = new ExecutionEngine(resources).dispatch(candidate, "query", "session", "todo", 1);
        assertThat(Json.object(request.getMessage())).containsOnlyKeys("query", "intent", "idempotencyKey");
        org.mockito.Mockito.verify(resources).prepare(candidate);
    }

    @Test
    void a2aExecutorKeepsBusinessMessageFields() throws Exception {
        var engine = new ExecutionEngine(Map.of(CandidateCard.Kind.AGENT, (candidate, envelope) ->
                InterruptRequests.create(Json.write(Map.of("query", "rewritten", "idempotencyKey", "old",
                        "executionResource", Map.of("archive_base64", "bytes"))),
                        Map.of("_interrupt_kind", "a2a_delegate", "agentName", candidate.adapter()), Map.of(), "")));
        var request = engine.dispatch(card(CandidateCard.Kind.AGENT), "original", "session", "todo", 1);
        assertThat(Json.object(request.getMessage())).containsExactlyInAnyOrderEntriesOf(
                Map.of("query", "original", "intent", "intent", "idempotencyKey", "session:todo"));
        assertThat(request.getExtraFields()).containsEntry("todoId", "todo").containsEntry("planRevision", 1);
    }

    @Test
    void executionKeySurvivesRetryAndRevisionButSeparatesTasksAndSessions() throws Exception {
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target", "execution-test")));
        var candidate = card(CandidateCard.Kind.AGENT);
        var original = Json.object(engine.dispatch(candidate, "query", "session", "todo", 1).getMessage());
        var retry = Json.object(engine.dispatch(candidate, "query", "session", "todo", 2).getMessage());
        var otherTask = Json.object(engine.dispatch(candidate, "query", "session", "other", 2).getMessage());
        var otherSession = Json.object(engine.dispatch(candidate, "query", "other", "todo", 1).getMessage());
        assertThat(original.get("idempotencyKey")).isEqualTo("session:todo").isEqualTo(retry.get("idempotencyKey"))
                .isNotEqualTo(otherTask.get("idempotencyKey")).isNotEqualTo(otherSession.get("idempotencyKey"));
    }

    @Test
    void localStartResumeUseTypedRequestReturnRealPauseOrResult() throws Exception {
        var delegate = org.mockito.Mockito.mock(LocalAgentDelegate.class);
        var session = org.mockito.Mockito.mock(AgentSessionApi.class);
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target", "execution-test")), "adapter",
                delegate);
        var candidate = card(CandidateCard.Kind.SKILL);
        assertThat(engine.supports(candidate)).isTrue();
        var request = engine.prepareLocal(candidate, "query", "session", "todo", 2);
        assertThat(request).isEqualTo(new LocalExecutionRequest("adapter", "cap", "query", "intent", "todo", 2,
                "session:todo", "name"));
        var waiting = new LocalAgentDelegate.Step(InterruptRequests.create("需要用户输入",
                Map.of("_interrupt_kind", "ask_user"), Map.of(), ""), null, Map.of());
        var completed = new LocalAgentDelegate.Step(null, Map.of("success", true), Map.of());
        org.mockito.Mockito.when(delegate.start(session, "parent", request)).thenReturn(waiting);
        org.mockito.Mockito.when(delegate.resume(session, "parent", "answer")).thenReturn(completed);
        assertThat(engine.startLocal(session, "parent", request)).isSameAs(waiting);
        assertThat(engine.resumeLocal(session, "parent", "answer")).isSameAs(completed);
        assertThatThrownBy(() -> engine.dispatch(candidate, "query", "session", "todo", 2))
                .hasMessageContaining("本地函数调用");
        var wrongTarget = new LocalExecutionRequest("other", "cap", "query", "intent", "todo", 2, "session:todo",
                "name");
        assertThatThrownBy(() -> engine.startLocal(session, "parent", wrongTarget))
                .isInstanceOf(IllegalArgumentException.class);
        org.mockito.Mockito.verify(delegate).start(session, "parent", request);
        org.mockito.Mockito.verify(delegate).resume(session, "parent", "answer");
        org.mockito.Mockito.verifyNoMoreInteractions(delegate);
    }

    @Test
    void localRequestRejectsMissingFieldsAndInvalidRevision() {
        assertThat(new LocalExecutionRequest("adapter", "cap", "query", "", "todo", 1, "session:todo", "name").intent())
                .isEmpty();
        assertThatThrownBy(() -> new LocalExecutionRequest("adapter", "cap", "", "intent", "todo", 1,
                "session:todo", "name"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalExecutionRequest("adapter", "cap", "query", "intent", "todo", 0,
                "session:todo", "name"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalExecutionRequest("adapter", "cap", "query", "intent", "todo", 1, null,
                "name"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void localRequestAllowsMissingDisplayNameForNeutralNarration() {
        assertThat(new LocalExecutionRequest("adapter", "cap", "query", "intent", "todo", 1,
                "session:todo", null).taskDisplayName()).isEmpty();
        assertThat(new LocalExecutionRequest("adapter", "cap", "query", "intent", "todo", 1,
                "session:todo", "").taskDisplayName()).isEmpty();
    }

    private static CandidateCard card(CandidateCard.Kind kind) {
        return new CandidateCard("cap", "name", "description", List.of(), List.of("query"),
                "adapter", "intent", CandidateCard.Risk.HIGH, null, kind);
    }
}
