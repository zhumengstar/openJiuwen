/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.deepagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.model.A2ADelegateArguments;
import com.openjiuwen.agents.intent.model.InitializedIntents;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.prompt.DefaultIntentPrompt;
import com.openjiuwen.agents.intent.result.A2ADelegateIntentResultFunction;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests intent selection, checkpoint restoration and tool call boundaries.
 *
 * @since 0.1.0
 */
class IntentConfirmationTest {
    private final AtomicInteger matches = new AtomicInteger();
    private final AtomicReference<List<IntentDefinition>> catalog = new AtomicReference<>(List.of());
    private final MemorySession session = new MemorySession();

    @Test
    void userResumeUsesSnapshotAfterCatalogChange() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(false));
        AgentCallbackContext first = call("original", Map.of("semantic", "我要换卡"));
        ToolInterruptException waiting = assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(first));
        PendingIntentSelection saved = IntentConfirmationHandler.pending(first).orElseThrow();
        AskUserRequest question = assertInstanceOf(AskUserRequest.class, waiting.getRequest());
        assertThat(question.getMessage()).isEqualTo("请选择要办理的业务：\n1. 借记卡换卡\n2. 信用卡换卡\n请回复编号。");
        assertThat(question.getQuestions()).containsExactly(Map.of("question", question.getMessage(), "confirmationId",
                saved.confirmationId(), "candidates", List.of(Map.of("intentId", "debit", "description", "借记卡换卡"),
                        Map.of("intentId", "credit", "description", "信用卡换卡"))));
        assertThat(question.getExtraFields()).containsEntry("confirmationId", saved.confirmationId());
        AgentCallbackContext invalid = call("original", Map.of("semantic", "我要换卡"));
        invalid.getExtra().put("_resume_user_input", Map.of("original", "都可以"));
        assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(invalid));
        assertThat(IntentConfirmationHandler.pending(invalid).orElseThrow().confirmationId())
                .isNotEqualTo(saved.confirmationId());
        // Recreate the rail and AgentSessionApi value via the JSON checkpoint, with a changed live catalog.
        catalog.set(List.of(remote("credit", "new-credit-agent")));
        IntentRoutingRail restored = new IntentRoutingRail(suite(false));
        AgentCallbackContext answer = call("original", Map.of("semantic", "我要换卡"));
        answer.getExtra().put("_resume_user_input", Map.of("original", "2"));
        restored.beforeToolCall(answer);
        ToolCallInputs inputs = assertInstanceOf(ToolCallInputs.class, answer.getInputs());
        assertThat((ToolCall.class.cast(inputs.getToolCall())).getId()).isEqualTo("original");
        assertThat(inputs.getToolName()).isEqualTo("a2a_delegate");
        assertThat(inputs.getToolArgs()).isEqualTo(Map.of("agentName", "credit-agent", "remoteInput", "我要换卡"));
        assertThat(answer.getExtra()).doesNotContainKey("_resume_user_input");
        assertThat(matches).hasValue(1);
    }

    @Test
    void structuredOutOfRangeOrStaleConfirmationEndsWithoutExecuting() {
        for (Map<String, Object> selection : List.of(
                Map.<String, Object>of("intentId", "credit", "confirmationId", "old"),
                Map.<String, Object>of("intentId", "foreign", "confirmationId", "current"))) {
            IntentRoutingRail rail = new IntentRoutingRail(suite(false));
            AgentCallbackContext first = call("original", Map.of("semantic", "replace"));
            assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(first));
            String confirmation = IntentConfirmationHandler.pending(first).orElseThrow().confirmationId();
            Map<String, Object> answer = new LinkedHashMap<>(selection);
            if ("current".equals(answer.get("confirmationId"))) {
                answer.put("confirmationId", confirmation);
            }
            AgentCallbackContext resumed = call("original", Map.of("semantic", "replace"));
            resumed.getExtra().put("_resume_user_input", answer);
            rail.beforeToolCall(resumed);
            assertThat(resumed.hasForceFinishRequest()).isTrue();
            ToolCallInputs inputs = assertInstanceOf(ToolCallInputs.class, resumed.getInputs());
            assertThat((ToolMessage.class.cast(inputs.getToolMsg())).getToolCallId()).isEqualTo("original");
            assertThat(inputs.getToolName()).isEqualTo("intent_match");
            assertThat(IntentConfirmationHandler.pending(resumed)).isEmpty();
        }
    }

    @Test
    void modelControlResultPreservesStateUntilNewSelectionCallExecutes() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(true));
        AgentCallbackContext first = call("match", Map.of("semantic", "replace credit card"));
        rail.beforeToolCall(first);
        rail.afterToolCall(first);
        ToolCallInputs firstInputs = assertInstanceOf(ToolCallInputs.class, first.getInputs());
        assertThat(firstInputs.getToolResult().toString()).contains("AMBIGUOUS").doesNotContain("remoteAgentId",
                "resultFunction", "credit-agent");
        String confirmation = IntentConfirmationHandler.pending(first).orElseThrow().confirmationId();
        AgentCallbackContext selected = call("execute",
                Map.of("selection", Map.of("intentId", "credit", "confirmationId", confirmation)));
        rail.beforeToolCall(selected);
        ToolCallInputs selectedInputs = assertInstanceOf(ToolCallInputs.class, selected.getInputs());
        assertThat((ToolCall.class.cast(selectedInputs.getToolCall())).getId()).isEqualTo("execute");
        assertThat(selectedInputs.getToolArgs())
                .isEqualTo(Map.of("agentName", "credit-agent", "remoteInput", "replace credit card"));
        assertThat(matches).hasValue(1);
        AgentCallbackContext duplicate = call("duplicate",
                Map.of("selection", Map.of("intentId", "credit", "confirmationId", confirmation)));
        rail.beforeToolCall(duplicate);
        assertThat(duplicate.hasForceFinishRequest()).isTrue();
    }

    @Test
    void malformedReplayOfOriginalModelCallEndsAsSelectionFailure() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(true));
        AgentCallbackContext first = call("same-call", Map.of("semantic", "replace"));
        rail.beforeToolCall(first);

        AgentCallbackContext replay = call("same-call", Map.of());
        ToolCallInputs replayInputs = assertInstanceOf(ToolCallInputs.class, replay.getInputs());
        replayInputs.setToolArgs("not-json");
        rail.beforeToolCall(replay);

        assertThat(replay.hasForceFinishRequest()).isTrue();
        assertThat(replay.consumeForceFinish().getResult()).containsEntry("code", "INTENT_SELECTION_FAILED");
        assertThat(replay.getExtra()).containsEntry("_skip_tool", true);
        assertThat(replayInputs.getToolName()).isEqualTo("intent_match");
        assertThat(matches).hasValue(1);
        assertThat(IntentConfirmationHandler.pending(replay)).isEmpty();
    }

    @Test
    void malformedNewModelCallStillRequestsUserConfirmation() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(true));
        rail.beforeToolCall(call("match", Map.of("semantic", "replace")));
        AgentCallbackContext selection = call("selection", Map.of());
        ToolCallInputs inputs = assertInstanceOf(ToolCallInputs.class, selection.getInputs());
        inputs.setToolArgs("not-json");

        assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(selection));

        PendingIntentSelection waiting = IntentConfirmationHandler.pending(selection).orElseThrow();
        assertThat(waiting.phase()).isEqualTo(PendingIntentSelection.Phase.WAITING_USER);
        assertThat(waiting.executionToolCallId()).isEqualTo("selection");
        assertThat(selection.hasForceFinishRequest()).isFalse();
        assertThat(matches).hasValue(1);
    }

    @Test
    void ambiguousDecisionRequiresAtLeastTwoCandidates() {
        AgentCallbackContext callback = call("match", Map.of("semantic", "replace"));
        IntentDecision empty = new IntentDecision(IntentDecisionStatus.AMBIGUOUS, null, null, null, List.of());
        IntentDecision single = new IntentDecision(IntentDecisionStatus.AMBIGUOUS, null, null, null,
                List.of(remote("debit", "debit-agent")));

        assertThrows(IllegalArgumentException.class,
                () -> IntentConfirmationHandler.begin(callback, empty, "replace", suite(false).config()));
        assertThrows(IllegalArgumentException.class,
                () -> IntentConfirmationHandler.begin(callback, single, "replace", suite(false).config()));
        assertThat(IntentConfirmationHandler.pending(callback)).isEmpty();
    }

    @Test
    void railRejectsUnnormalizedResponsesWhenModelBridgeIsAbsent() {
        for (List<ToolCall> calls : List.of(List.<ToolCall>of(), List.of(tool("ask_user")),
                List.of(tool("intent_match"), tool("a2a_delegate")))) {
            IntentRoutingRail rail = new IntentRoutingRail(suite(true));
            AgentCallbackContext first = call("match", Map.of("semantic", "replace"));
            rail.beforeToolCall(first);
            IntentPromptRail prompt = new IntentPromptRail(rail.toolCard(), DefaultIntentPrompt.ROUTING_INSTRUCTIONS);
            ModelCallInputs model = new ModelCallInputs();
            model.setResponse(AssistantMessage.builder().content("cannot choose").toolCalls(calls).build());
            AgentCallbackContext callback = AgentCallbackContext.builder().session(session).inputs(model).build();
            prompt.beforeModelCall(callback);
            assertThat(model.getTools()).extracting(item -> (ToolInfo.class.cast(item)).getName())
                    .containsExactly("intent_match");
            prompt.afterModelCall(callback);
            assertThat(callback.hasForceFinishRequest()).isTrue();
            assertThat(IntentConfirmationHandler.pending(callback)).isEmpty();
        }
    }

    @Test
    void ordinaryRemoteParallelBatchRemainsAllowed() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(false));
        IntentPromptRail prompt = new IntentPromptRail(rail.toolCard(), DefaultIntentPrompt.ROUTING_INSTRUCTIONS);
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setResponse(
                AssistantMessage.builder().toolCalls(List.of(tool("a2a_delegate"), tool("a2a_delegate"))).build());
        AgentCallbackContext callback = AgentCallbackContext.builder().session(session).inputs(inputs).build();
        prompt.afterModelCall(callback);
        assertThat(callback.hasForceFinishRequest()).isFalse();
    }

    @Test
    void resumeWithoutCandidateStateFailsWithoutRematching() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(false));
        AgentCallbackContext callback = call("lost", Map.of("semantic", "replace"));
        callback.getExtra().put("_resume_user_input", "2");
        rail.beforeToolCall(callback);
        assertThat(callback.hasForceFinishRequest()).isTrue();
        assertThat(matches).hasValue(0);
    }

    @Test
    void numericTextIsAnIndexAndStructuredInputCanSelectNumericId() {
        for (boolean structured : List.of(false, true)) {
            catalog.set(List.of(remote("2", "numeric-id-agent"), remote("credit", "credit-agent")));
            IntentRoutingRail rail = new IntentRoutingRail(suite(false));
            AgentCallbackContext first = call("original", Map.of("semantic", "replace"));
            assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(first));
            String confirmation = IntentConfirmationHandler.pending(first).orElseThrow().confirmationId();
            AgentCallbackContext answer = call("original", Map.of("semantic", "replace"));
            answer.getExtra().put("_resume_user_input",
                    structured ? Map.of("intentId", "2", "confirmationId", confirmation) : "2");
            rail.beforeToolCall(answer);
            ToolCallInputs inputs = assertInstanceOf(ToolCallInputs.class, answer.getInputs());
            assertThat(inputs.getToolArgs()).isEqualTo(
                    Map.of("agentName", structured ? "numeric-id-agent" : "credit-agent", "remoteInput", "replace"));
            IntentConfirmationHandler.clear(answer);
        }
    }

    @Test
    void rejectedTargetBypassCannotReachLaterTargetRails() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(true));
        AgentCallbackContext first = call("match", Map.of("semantic", "replace"));
        rail.beforeToolCall(first);
        AgentCallbackContext bypass = call("bypass", Map.of("agentName", "credit-agent"));
        ToolCallInputs inputs = assertInstanceOf(ToolCallInputs.class, bypass.getInputs());
        inputs.setToolName("a2a_delegate");
        (ToolCall.class.cast(inputs.getToolCall())).setName("a2a_delegate");
        rail.beforeToolCall(bypass);
        assertThat(bypass.hasForceFinishRequest()).isTrue();
        assertThat(bypass.getExtra()).containsEntry("_skip_tool", true);
        assertThat(inputs.getToolName()).isEqualTo("intent_match");
        assertThat((ToolCall.class.cast(inputs.getToolCall())).getName()).isEqualTo("intent_match");
        assertThat((ToolMessage.class.cast(inputs.getToolMsg())).getToolCallId()).isEqualTo("bypass");
        assertThat(matches).hasValue(1);
    }

    @Test
    void corruptCheckpointEndsWithoutMatching() {
        for (String raw : List.of("null", "{}", "invalid")) {
            session.updateState(Map.of("intent_suite.pending_selection", raw));
            AgentCallbackContext callback = call("restore", Map.of("semantic", "replace"));
            new IntentRoutingRail(suite(false)).beforeToolCall(callback);
            assertThat(callback.hasForceFinishRequest()).isTrue();
            assertThat(IntentConfirmationHandler.pending(callback)).isEmpty();
        }
        assertThat(matches).hasValue(0);
    }

    @Test
    void commonChoiceTextUsesTheSavedCandidateOrder() {
        for (String text : List.of("2。", " 2. ", "第二个")) {
            IntentRoutingRail rail = new IntentRoutingRail(suite(false));
            AgentCallbackContext first = call("original", Map.of("semantic", "我要换卡"));
            assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(first));
            AgentCallbackContext answer = call("original", Map.of("semantic", "我要换卡"));
            answer.getExtra().put("_resume_user_input", text);
            rail.beforeToolCall(answer);
            ToolCallInputs inputs = assertInstanceOf(ToolCallInputs.class, answer.getInputs());
            assertThat(inputs.getToolArgs()).isEqualTo(Map.of("agentName", "credit-agent", "remoteInput", "我要换卡"));
            IntentConfirmationHandler.clear(answer);
        }
        assertThat(matches).hasValue(3);
    }

    @Test
    void completingOneSessionKeepsAnotherSessionsWaitingSelection() {
        IntentRoutingRail rail = new IntentRoutingRail(suite(false));
        AgentCallbackContext first = call("first", Map.of("semantic", "first task"));
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(tool("intent_match"));
        inputs.setToolName("intent_match");
        inputs.setToolArgs(Map.of("semantic", "second task"));
        AgentCallbackContext second = AgentCallbackContext.builder().session(new MemorySession()).inputs(inputs)
                .build();
        assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(first));
        assertThrows(ToolInterruptException.class, () -> rail.beforeToolCall(second));
        PendingIntentSelection waiting = IntentConfirmationHandler.pending(second).orElseThrow();
        first.getExtra().put("_resume_user_input", "2");
        rail.beforeToolCall(first);
        rail.afterToolCall(first);
        assertThat(IntentConfirmationHandler.pending(first)).isEmpty();
        assertThat(IntentConfirmationHandler.pending(second)).contains(waiting);
        assertThat(matches).hasValue(2);
    }

    @Test
    void missingModelClearsPendingSelectionAndFinishesWithFailure() {
        new IntentRoutingRail(suite(true)).beforeToolCall(call("match", Map.of("semantic", "replace")));
        DeepAgent agent = new DeepAgent(null, DeepAgentConfig.builder().build(), null);
        AgentCallbackContext callback = AgentCallbackContext.builder().session(session).agent(agent.getAgent())
                .inputs(new ModelCallInputs()).build();
        new IntentPromptRail(ToolCard.builder().id("intent_match").name("intent_match").build(), "route")
                .beforeModelCall(callback);
        assertThat(callback.consumeForceFinish().getResult()).containsEntry("code", "INTENT_SELECTION_FAILED");
        assertThat(IntentConfirmationHandler.pending(callback)).isEmpty();
    }

    private IntentSuite suite(boolean model) {
        IntentSuiteConfig.DisambiguationStrategy strategy = model
                ? IntentSuiteConfig.DisambiguationStrategy.MODEL
                : IntentSuiteConfig.DisambiguationStrategy.USER;
        List<IntentDefinition> current = catalog.get();
        catalog.set(List.of());
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.builder().disambiguationStrategy(strategy).build())
                .initializer((config, input) -> new InitializedIntents(catalog.get(), null)).matcher(context -> {
                    matches.incrementAndGet();
                    return context.catalogSnapshot().initializedIntents().matchableIntents();
                }).build();
        catalog.set(current.isEmpty()
                ? List.of(remote("debit", "debit-agent"), remote("credit", "credit-agent"))
                : current);
        suite.replaceCatalog(IntentCatalogInput.empty());
        return suite;
    }

    private AgentCallbackContext call(String id, Map<String, Object> arguments) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(ToolCall.builder().id(id).name("intent_match").build());
        inputs.setToolName("intent_match");
        inputs.setToolArgs(arguments);
        return AgentCallbackContext.builder().session(session).inputs(inputs).build();
    }

    private static ToolCall tool(String name) {
        return ToolCall.builder().id(name).name(name).arguments("{}").build();
    }

    private static IntentDefinition remote(String id, String target) {
        return new IntentDefinition(id, "debit".equals(id) ? "借记卡换卡" : "信用卡换卡", new A2ADelegateIntentResultFunction(),
                new A2ADelegateArguments(target));
    }

    private static final class MemorySession implements AgentSessionApi {
        private final Map<String, Object> state = new LinkedHashMap<>();

        /**
         * Provides streamIterator through the native Core API.
         *
         * @return the native API result
         */
        public Iterator<Object> streamIterator() {
            return List.of().iterator();
        }

        /**
         * Provides writeStream through the native Core API.
         *
         * @param value value value
         */
        public void writeStream(Object value) {
        }

        @Override
        public String getSessionId() {
            return "selection-test";
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        /**
         * Merges checkpoint values into this test session.
         *
         * @param value state entries to store
         */
        @Override
        public void updateState(Map<String, Object> value) {
            state.putAll(value);
        }
    }
}
