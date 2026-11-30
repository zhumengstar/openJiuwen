/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.moaagent.agent.execution.LocalExecutionRequest;
import com.moaagent.agent.execution.local.LocalDelegationIds;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证 LocalSkillDelegate 的行为及回归场景。
 *
 * @since 0.1.0
 */
class LocalSkillDelegateTest {
    @Test
    void projectsLatestVerifiedResultWithoutPrivateFacts() {
        var parent = new MemorySession();
        var child = mock(AgentSession.class);
        var state = new SkillSession();
        state.setExecutionId("execution");
        state.setState("COMPLETED");
        state.setResults(Map.of("query", Map.of("private", "older"),
                "earn", Map.of("private", "current")));
        state.setResultVersions(Map.of("query", 1, "earn", 2));
        state.setOutcome(Map.of("protocol", "native_skill_v1", "success", true, "status", "completed"));
        when(child.getState(SkillSession.KEY)).thenAnswer(call -> Json.write(state));
        var calls = new ArrayList<String>();
        var delegate = new LocalSkillDelegate(Map.of("support-skill", (identity, output) -> mock(DeepAgent.class)),
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                (definition, operation, result) -> {
                    calls.add(definition + ":" + operation);
                    return Map.of("private", result.get("private"));
                });
        var success = org.springframework.test.util.ReflectionTestUtils.invokeMethod(delegate,
                "completeStep", parent, executionContext(false), child, null);
        var completed = assertInstanceOf(com.moaagent.agent.execution.LocalAgentDelegate.Step.class, success);
        assertThat(calls).containsExactly("support-skill:earn");
        assertThat(completed.completionFacts()).containsEntry("private", "current");
        assertThat(Json.write(completed.result())).doesNotContain("private", "current");
        assertThat(parent.getState(LocalSkillDelegate.STATE_KEY)).isEqualTo("{}");

        state.setOutcome(Map.of("protocol", "native_skill_v1", "success", false, "status", "failed"));
        var failure = assertInstanceOf(com.moaagent.agent.execution.LocalAgentDelegate.Step.class,
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(delegate, "completeStep", parent,
                        executionContext(false), child, null));
        assertThat(failure.completionFacts()).isEmpty();
        assertThat(calls).hasSize(1);

        state.setState("ACTIVE");
        var interruption = mock(ToolCallInterruptRequest.class);
        when(interruption.getToolCallId()).thenReturn("child-call");
        when(interruption.getExtraFields()).thenReturn(Map.of());
        var pending = assertInstanceOf(com.moaagent.agent.execution.LocalAgentDelegate.Step.class,
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(delegate, "completeStep", parent,
                        executionContext(false), child, interruption));
        assertThat(pending.completionFacts()).isEmpty();
        assertThat(calls).hasSize(1);
    }

    @Test
    void snapshotsNestedCompletionFactsAndRejectsOversizedUtf8Projection() {
        var parent = new MemorySession();
        var child = mock(AgentSession.class);
        var state = new SkillSession();
        state.setExecutionId("execution");
        state.setState("COMPLETED");
        state.setResults(Map.of("query", Map.of("private", "verified")));
        state.setResultVersions(Map.of("query", 1));
        state.setOutcome(Map.of("protocol", "native_skill_v1", "success", true, "status", "completed"));
        when(child.getState(SkillSession.KEY)).thenAnswer(call -> Json.write(state));
        var nested = new HashMap<String, Object>();
        var values = new ArrayList<>(List.of("verified"));
        nested.put("values", values);
        var delegate = new LocalSkillDelegate(Map.of("support-skill", (identity, output) -> mock(DeepAgent.class)),
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                (definition, operation, result) -> Map.of("support", nested));

        var completed = assertInstanceOf(com.moaagent.agent.execution.LocalAgentDelegate.Step.class,
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(delegate, "completeStep", parent,
                        executionContext(false), child, null));
        values.set(0, "changed");
        nested.put("extra", "changed");
        assertThat(Json.object(completed.completionFacts().get("support")))
                .containsEntry("values", List.of("verified")).doesNotContainKey("extra");

        var tooLarge = new LocalSkillDelegate(Map.of("support-skill", (identity, output) -> mock(DeepAgent.class)),
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                (definition, operation, result) -> Map.of("text", "文".repeat(3000)));
        var rejected = assertInstanceOf(com.moaagent.agent.execution.LocalAgentDelegate.Step.class,
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(tooLarge, "completeStep", parent,
                        executionContext(false), child, null));
        assertThat(rejected.completionFacts()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("projectionFailures")
    void completionFactsFailurePreservesSuccessfulBusinessOutcome(RuntimeException failure) {
        var parent = new MemorySession();
        var child = mock(AgentSession.class);
        var state = new SkillSession();
        state.setExecutionId("execution");
        state.setState("COMPLETED");
        state.setResults(Map.of("query", Map.of("capacity", 100)));
        state.setResultVersions(Map.of("query", 1));
        state.setOutcome(Map.of("protocol", "native_skill_v1", "success", true, "status", "completed"));
        state.setResponseMetadata(Map.of("leadOut", Map.of("items",
                List.of(Map.of("capabilityId", "cap.capacity", "hint", "Check the latest capacity?")))));
        when(child.getState(SkillSession.KEY)).thenReturn(Json.write(state));
        var delegate = new LocalSkillDelegate(Map.of("support-skill", (identity, output) -> mock(DeepAgent.class)),
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                (definition, operation, result) -> {
                    throw failure;
                });

        var completed = assertInstanceOf(com.moaagent.agent.execution.LocalAgentDelegate.Step.class,
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(delegate, "completeStep", parent,
                        executionContext(false), child, null));

        assertThat(Json.object(completed.result())).containsEntry("success", true).containsEntry("status", "completed");
        assertThat(completed.responseMetadata()).isEqualTo(state.getResponseMetadata()).containsKey("leadOut");
        assertThat(completed.completionFacts()).isEmpty();
        assertThat(parent.getState(LocalSkillDelegate.STATE_KEY)).isEqualTo("{}");
    }

    @Test
    void interruptionSavesAcceptedExchangeWithItsOwnPendingExecution() {
        var parent = new MemorySession();
        IntentHandoff.remember(parent, "好的", Map.of("sourceAgent", "support-l2",
                "displayedText", "需要查询最新容量吗？", "secret", "private"));
        var child = mock(AgentSession.class);
        when(child.getEnv(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV))
                .thenReturn(IntentHandoff.current(parent));
        var interruption = mock(ToolCallInterruptRequest.class);
        when(interruption.getToolCallId()).thenReturn("child-call");
        when(interruption.getExtraFields()).thenReturn(Map.of());

        var delegate = new LocalSkillDelegate(identity -> mock(DeepAgent.class));
        var step = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                delegate, "completeStep", parent, executionContext(false),
                child, interruption);

        assertThat(assertInstanceOf(com.moaagent.agent.execution.LocalAgentDelegate.Step.class,
                step).interruption()).isNotNull();
        var pending = Json.object(parent.getState(LocalSkillDelegate.STATE_KEY));
        assertThat(pending).containsEntry("execution", "execution").containsEntry("parent_call", "parent-call")
                .containsEntry("child_call", "child-call").containsEntry("definition", "support-skill");
        assertThat(Json.object(pending.get("serviceLeadOut"))).containsEntry("reply", "好的")
                .containsEntry("displayedText", "需要查询最新容量吗？").containsEntry("secret", "private");
        assertThat(IntentHandoff.modelProjection(Json.object(pending.get("serviceLeadOut"))))
                .doesNotContainKey("secret");
        IntentHandoff.clear(parent);
        assertThat(Json.object(pending.get("serviceLeadOut"))).containsEntry("reply", "好的");
    }

    @Test
    void childReceivesAcceptedExchangeAndOwnSnapshot() {
        var parent = mock(AgentSession.class);
        var state = new HashMap<String, Object>();
        when(parent.getState(any())).thenAnswer(call -> state.get(call.getArgument(0)));
        org.mockito.Mockito.doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        })
                .when(parent).updateState(any());
        when(parent.getEnvs()).thenReturn(Map.of(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV,
                Map.of("displayedText", "stale"), "runtime.response_metadata", new HashMap<>()));
        var agent = mock(DeepAgent.class);
        when(agent.getCard()).thenReturn(AgentCard.builder().id("support-skill").build());

        AgentSession empty = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                LocalSkillDelegate.class, "createChild", parent, agent, "session:empty",
                Map.<String, Object>of(), executionContext(false));
        assertThat(empty.getEnv(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV)).isNull();
        assertThat(empty.getEnv("runtime.response_metadata")).isNull();

        IntentHandoff.remember(parent, "yes", Map.of("displayedText", "Check the capacity?",
                "sourceAgent", "support-l2", "secret", "private"));
        AgentSession started = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                LocalSkillDelegate.class, "createChild", parent, agent, "session:start",
                Map.<String, Object>of(), executionContext(false));
        Map<String, Object> exchange = Json.object(started.getEnv(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV));
        assertThat(exchange).containsEntry("reply", "yes").containsEntry("displayedText", "Check the capacity?")
                .containsEntry("secret", "private");
        assertThat(IntentHandoff.modelProjection(exchange)).doesNotContainKey("secret");

        IntentHandoff.clear(parent);
        AgentSession resumed = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                LocalSkillDelegate.class, "createChild", parent, agent, "session:resume",
                Map.<String, Object>of("child_call", "call", "serviceLeadOut", exchange), executionContext(true));
        assertThat(Json.object(resumed.getEnv(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV))).isEqualTo(exchange);
        AgentSession unrelated = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                LocalSkillDelegate.class, "createChild", parent, agent, "session:unrelated",
                Map.<String, Object>of("child_call", "call"), executionContext(true));
        assertThat(unrelated.getEnv(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV)).isNull();
    }

    @Test
    void hostedSkillsHaveDistinctSessionsAndReleaseOwnState() {
        var children = new ArrayList<AgentSession>();
        var request = new LocalExecutionRequest("skill-agent", "cap", "query", "intent", "todo", 1,
                "same-execution", "name");
        try (var runner = mockStatic(Runner.class)) {
            for (String host : List.of("venue-l1", "support-l2", "venue-l1")) {
                var delegate = new LocalSkillDelegate(execution -> {
                    var agent = mock(DeepAgent.class);
                    when(agent.getCard()).thenReturn(AgentCard.builder()
                            .id(host + ":skill-agent-" + execution).build());
                    when(agent.stream(any(), any(AgentSessionApi.class), any())).thenAnswer(invocation -> {
                        children.add(invocation.getArgument(1));
                        return List.of().iterator();
                    });
                    return agent;
                });
                delegate.start(new MemorySession(), "parent", request);
            }
            assertThat(children).hasSize(3);
            assertThat(children.get(0).getSessionId()).isNotEqualTo(children.get(1).getSessionId())
                    .isEqualTo(children.get(2).getSessionId());
            runner.verify(() -> Runner.release(children.get(0).getSessionId()), org.mockito.Mockito.times(2));
            runner.verify(() -> Runner.release(children.get(1).getSessionId()));
            runner.verify(() -> Runner.release("session"), org.mockito.Mockito.never());
        }
    }

    @Test
    void childMapsMatchingMetadataWithoutSharingCollector() {
        var parent = org.mockito.Mockito.mock(com.openjiuwen.core.session.AgentSession.class);
        var collector = new HashMap<String, Object>();
        collector.put("parent", "private");
        var external = LocalDelegationIds.external("parent-call", "child-call");
        var remote = Map.of(external, Map.of("leadOut", Map.of("items", java.util.List.of())),
                "unrelated-call", Map.of("secret", "not-for-child"));
        org.mockito.Mockito.when(parent.getEnvs()).thenReturn(Map.of("runtime.response_metadata", collector,
                "runtime.remote_response_metadata", remote,
                com.moaagent.agent.interaction.ConversationInteractionContext.ENV_KEY, new Object()));
        org.mockito.Mockito.when(parent.getEnv("runtime.remote_response_metadata")).thenReturn(remote);
        var agent = org.mockito.Mockito.mock(com.openjiuwen.harness.deep_agent.DeepAgent.class);
        org.mockito.Mockito.when(agent.getCard()).thenReturn(
                com.openjiuwen.core.singleagent.schema.AgentCard.builder().id("child").build());
        com.openjiuwen.core.session.AgentSession child = org.springframework.test.util
                .ReflectionTestUtils.invokeMethod(
                LocalSkillDelegate.class, "createChild", parent, agent, "session:child",
                Map.<String, Object>of("child_call", "child-call"), executionContext(true));
        assertThat(child.getEnv("runtime.response_metadata")).isNull();
        assertThat(child.getEnv(com.moaagent.agent.interaction.ConversationInteractionContext.ENV_KEY)).isNull();
        assertThat(com.openjiuwen.service.adapters.agentcore.ext.context.RemoteResponseMetadataAccessor
                .forToolCall(child, "child-call")).containsKey("leadOut");
        assertThat(com.openjiuwen.service.adapters.agentcore.ext.context.RemoteResponseMetadataAccessor
                .forToolCall(child, "unrelated-call")).isEmpty();
        com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor.put(child, "leak", true);
        assertThat(collector).containsOnlyKeys("parent");
    }
    @Test
    void routesResumeUsingPersistedDefinitionAndRejectsRemovedDefinitions() {
        var selected = new java.util.ArrayList<String>();
        var delegate = new LocalSkillDelegate(Map.of("first", (identity, output) -> {
            selected.add("first:" + identity);
            throw new IllegalStateException("test factory");
        }, "second", (identity, output) -> {
            selected.add("second:" + identity);
            throw new IllegalStateException("test factory");
        }), com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled());
        var session = new MemorySession();
        delegate.start(session, "parent", new LocalExecutionRequest("first", "cap", "query", "intent", "todo", 1,
                "session:todo", "任务"));
        session.updateState(Map.of(LocalSkillDelegate.STATE_KEY, Json.write(Map.of("execution", "session:todo",
                "parent_call", "parent", "child_call", "child", "definition", "second"))));
        delegate.resume(session, "parent", "answer");
        assertThat(selected).hasSize(2);
        assertThat(selected.get(0)).startsWith("first:");
        assertThat(selected.get(1)).startsWith("second:");
        assertThat(selected.get(0).substring(6)).isNotEqualTo(selected.get(1).substring(7));
        assertThatThrownBy(() -> delegate.start(session, "parent", new LocalExecutionRequest("missing", "cap",
                "query", "intent", "todo", 1, "session:todo", "任务")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void staleOrOverlapRequestsKeepCheckpointAndAgent() {
        var created = new AtomicInteger();
        var delegate = new LocalSkillDelegate(identity -> {
            created.incrementAndGet();
            throw new AssertionError();
        });
        AgentSessionApi session = new MemorySession();
        String state = Json.write(Map.of("execution", "session:todo", "parent_call", "parent", "child_call",
                "current"));
        session.updateState(Map.of(LocalSkillDelegate.STATE_KEY, state));
        Object stale = LocalDelegationIds.incoming(LocalDelegationIds.external("parent", "old"), "yes").getValue();
        assertThatThrownBy(() -> delegate.resume(session, "parent", stale)).isInstanceOf(IllegalArgumentException
                .class);
        assertThatThrownBy(() -> delegate.resume(session, "different", "yes")).isInstanceOf(IllegalStateException
                .class);
        var request = new LocalExecutionRequest("skill-agent", "cap", "query", "intent", "todo", 1, "session:todo",
                "name");
        assertThatThrownBy(() -> delegate.start(session, "parent", request))
                .isInstanceOf(IllegalStateException.class);
        assertThat(created).hasValue(0);
        assertThat(session.getState(LocalSkillDelegate.STATE_KEY)).isEqualTo(state);
    }

    @Test
    void callbackWithoutPendingExecutionDoesNotLaunchSkill() {
        var delegate = new LocalSkillDelegate(identity -> {
            throw new AssertionError();
        });
        assertThatThrownBy(() -> delegate.resume(new MemorySession(), "parent", "yes"))
                .isInstanceOf(IllegalStateException.class);
    }

    private static List<RuntimeException> projectionFailures() {
        return List.of(new IllegalStateException("invalid extension result"),
                new UnsupportedOperationException("unexpected extension failure"));
    }

    private static Object executionContext(boolean resuming) {
        var type = org.springframework.util.ClassUtils.resolveClassName(
                LocalSkillDelegate.class.getName() + "$ExecutionContext", LocalSkillDelegate.class.getClassLoader());
        return org.springframework.beans.BeanUtils.instantiateClass(type.getDeclaredConstructors()[0],
                "parent-call", "execution", "support-skill", resuming);
    }

    private static final class MemorySession implements TestSession {
        private final Map<String, Object> state = new HashMap<>();

        @Override
        public String getSessionId() {
            return "session";
        }
        @Override
        public Object getState(String key) {
            return state.get(key);
        }
        @Override
        public void updateState(Map<String, Object> update) {
            state.putAll(update);
        }
    }
}
