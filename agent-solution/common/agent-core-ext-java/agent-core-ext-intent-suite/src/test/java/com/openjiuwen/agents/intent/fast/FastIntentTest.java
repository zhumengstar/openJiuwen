/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.exception.TaskCountRecognitionException;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.InvokeToolAction;
import com.openjiuwen.agents.intent.model.TaskCountContext;
import com.openjiuwen.agents.intent.model.TaskCountDecision;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.agents.intent.spi.TaskCountRecognizer;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.EventInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies fast-intent selection, model bypass, continuation and failure handling.
 *
 * @since 0.1.1
 */
class FastIntentTest {
    private static final IntentMatcher FIRST = context -> List
            .of(context.catalogSnapshot().initializedIntents().matchableIntents().get(0));

    @Test
    void bridgePreservesMultimodalClientCapabilities() {
        Model.ModelClient client = mock(Model.ModelClient.class);
        Model bridge = new FastIntentModelBridge(new Model(client));
        var image = CompletableFuture.completedFuture(new ImageGenerationResponse());
        when(client.generateImage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(image);
        assertThat(bridge.generateImage(List.of(new UserMessage("image")))).isSameAs(image);
        var speech = CompletableFuture.completedFuture(new AudioGenerationResponse());
        when(client.generateSpeech(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(speech);
        assertThat(bridge.generateSpeech(List.of(new UserMessage("speech")))).isSameAs(speech);
        var video = CompletableFuture.completedFuture(new VideoGenerationResponse());
        when(client.generateVideo(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(video);
        assertThat(bridge.generateVideo(List.of(new UserMessage("video")))).isSameAs(video);
    }

    private static IntentSuite suite() {
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer()).matcher(FIRST).build();
        suite.replaceCatalog(new IntentCatalogInput(
                List.of(), List
                        .of(new CustomIntentRegistration("balance", "balance",
                                context -> new InvokeToolAction("a2a_delegate",
                                        Map.of("agentName", "balance", "remoteInput", context.routingSemantic())))),
                null));
        return suite;
    }

    private static AgentCallbackContext context(FastIntentInvocationState state, EventInputs inputs) {
        Map<String, Object> extra = new LinkedHashMap<>();
        if (state != null) {
            extra.put("run_context", Map.of(FastIntentInvocationState.KEY, state));
        }
        return AgentCallbackContext.builder().inputs(inputs).extra(extra).build();
    }

    private static ModelCallInputs messages() {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(new ArrayList<>(List.of(new UserMessage("余额"))));
        inputs.setTools(new ArrayList<>());
        return inputs;
    }

    private static FastIntentInvocationState pending() {
        FastIntentInvocationState state = FastIntentInvocationState.newRequest("余额");
        state.register("fast-intent:one", "balance");
        return state;
    }

    private static ToolCallInputs result(String id, Object value) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName("a2a_delegate");
        inputs.setToolCall(ToolCall.builder().id(id).name("a2a_delegate").arguments("{}").build());
        inputs.setToolResult(value);
        return inputs;
    }

    private static List<BaseMessage> directive(FastIntentInvocationState state) {
        return new ArrayList<>(List.of(new UserMessage("余额"),
                new FastIntentDirectiveMessage(new FastIntentDirective(state.toolCallId(), 1, "balance",
                        new InvokeToolAction("a2a_delegate", Map.of("agentName", "balance", "remoteInput", "余额")),
                        state))));
    }

    @Test
    void ambiguousFastResultFailsWithoutCallingModelOrSelectingFirst() {
        var intents = List.of(
                new com.openjiuwen.agents.intent.model.IntentDefinition("one", "one",
                        new com.openjiuwen.agents.intent.result.A2ADelegateIntentResultFunction(),
                        new com.openjiuwen.agents.intent.model.A2ADelegateArguments("one")),
                new com.openjiuwen.agents.intent.model.IntentDefinition("two", "two",
                        new com.openjiuwen.agents.intent.result.A2ADelegateIntentResultFunction(),
                        new com.openjiuwen.agents.intent.model.A2ADelegateArguments("two")));
        AtomicReference<List<com.openjiuwen.agents.intent.model.IntentDefinition>> catalog = new AtomicReference<>(
                List.of());
        IntentMatcher multi = ctx -> ctx.catalogSnapshot().initializedIntents().matchableIntents();
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults()).initializer(
                (config, input) -> new com.openjiuwen.agents.intent.model.InitializedIntents(catalog.get(), null))
                .matcher(multi).build();
        catalog.set(intents);
        suite.replaceCatalog(IntentCatalogInput.empty());
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("replace"), messages());
        new FastIntentRail(suite, FastIntentConfig.defaults(), ctx -> TaskCountDecision.SINGLE, multi)
                .beforeModelCall(callback);
        assertThat(callback.consumeForceFinish().getResult().toString()).contains("FAST_INTENT_AMBIGUOUS");
        ModelCallInputs inputs = assertInstanceOf(ModelCallInputs.class, callback.getInputs());
        assertThat(inputs.getMessages()).noneMatch(FastIntentDirectiveMessage.class::isInstance);
    }

    @Test
    void normalModelDelegationPreservesIdentityAndArguments() throws Exception {
        Model model = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        FastIntentModelBridge bridge = new FastIntentModelBridge(model);
        List<BaseMessage> messages = messages().getMessages().stream().map(BaseMessage.class::cast).toList();
        Map<String, Object> kwargs = new LinkedHashMap<>();
        var options = ModelInvokeOptions.builder().tools(List.of()).temperature(0.2F).topP(0.8F).model("m")
                .maxTokens(123).stop("s").timeout(3F).extraFields(kwargs).build();
        AssistantMessage expected = AssistantMessage.builder().content("slow").build();
        when(model.invoke(messages, options)).thenReturn(CompletableFuture.completedFuture(expected));
        assertThat(bridge.invoke(messages, options).toCompletableFuture().join()).isSameAs(expected);
        assertThat(bridge.delegate()).isSameAs(model);
        assertThat(messages).hasSize(1);
        verify(model).invoke(messages, options);
    }

    @Test
    void syntheticInvokeAndStreamDoNotCallDelegate() throws Exception {
        Model model = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        FastIntentModelBridge bridge = new FastIntentModelBridge(model);
        List<BaseMessage> messages = directive(pending());
        AssistantMessage result = bridge.invoke(messages, null).toCompletableFuture().join();
        assertThat(result.getToolCalls()).hasSize(1);
        assertThat(result.getToolCalls().get(0).getName()).isEqualTo("a2a_delegate");
        assertThat(result.getToolCalls().get(0).getArguments()).contains("remoteInput");
        assertThat(messages).hasSize(1);
        var iterator = bridge.stream(directive(pending()), null);
        assertThat(iterator.next().getToolCalls().get(0).getId()).startsWith("fast-intent:");
        assertThat(iterator.hasNext()).isFalse();
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).invoke(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).stream(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void asyncResubscriptionNeverFallsIntoRealModel() {
        Model model = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        FastIntentModelBridge bridge = new FastIntentModelBridge(model);
        var mono = bridge.invokeAsync(directive(pending()), null);
        assertThat(mono.block().getToolCalls()).hasSize(1);
        assertThat(mono.block().getToolCalls()).hasSize(1);
        var flux = bridge.streamAsync(directive(pending()), null);
        assertThat(flux.collectList().block()).hasSize(1);
        assertThat(flux.collectList().block()).hasSize(1);
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never())
                .invokeAsync(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never())
                .streamAsync(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).invoke(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).stream(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void duplicateDirectivesFailClosed() {
        Model model = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        FastIntentModelBridge bridge = new FastIntentModelBridge(model);
        List<BaseMessage> messages = directive(pending());
        messages.addAll(directive(pending()));
        assertThatThrownBy(() -> bridge.invoke(messages, null).toCompletableFuture().join())
                .hasMessage("FAST_INTENT_DIRECTIVE_CONFLICT");
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).invoke(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).stream(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void unknownMultipleAndRecognizerFailureOnlyAttemptOnce() {
        for (TaskCountDecision count : List.of(TaskCountDecision.UNKNOWN, TaskCountDecision.MULTIPLE)) {
            AtomicInteger calls = new AtomicInteger();
            FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> {
                calls.incrementAndGet();
                return count;
            }, c -> {
                throw new AssertionError();
            });
            AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
            rail.beforeModelCall(callback);
            rail.beforeModelCall(callback);
            assertThat(calls.get()).isEqualTo(1);
            assertThat(callback.hasForceFinishRequest()).isFalse();
        }
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> {
            throw new TaskCountRecognitionException("unavailable", new java.io.IOException("unavailable"));
        }, FIRST);
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        rail.beforeModelCall(callback);
        assertThat(callback.hasForceFinishRequest()).isFalse();
    }

    @Test
    void recognizerRuntimeFailureFallsThroughToModel() {
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), context -> {
            throw new IllegalStateException("third-party recognizer defect");
        }, FIRST);
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());

        assertThatCode(() -> rail.beforeModelCall(callback)).doesNotThrowAnyException();
        assertThat(callback.hasForceFinishRequest()).isFalse();
    }

    @Test
    void taskCountProjectionKeepsOnlyBoundedBusinessText() {
        List<Object> history = new ArrayList<>();
        history.add(new SystemMessage("secret prompt"));
        history.add(AssistantMessage.builder().content("hidden tool context")
                .toolCalls(List.of(ToolCall.builder().id("call-1").name("tool").arguments("{}").build())).build());
        for (int index = 0; index < 25; index++) {
            history.add(new UserMessage("message-" + index + "-" + "x".repeat(5000)));
        }
        AtomicReference<TaskCountContext> observed = new AtomicReference<>();
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), context -> {
            observed.set(context);
            return TaskCountDecision.MULTIPLE;
        }, FIRST);

        ModelCallInputs inputs = new ModelCallInputs();

        inputs.setMessages(history);

        inputs.setTools(new ArrayList<>());
        rail.beforeModelCall(context(FastIntentInvocationState.newRequest("余额"), inputs));

        assertThat(observed.get().messages()).hasSize(20).allSatisfy(message -> {
            assertThat(message.role()).isEqualTo("user");
            assertThat(message.content()).hasSize(4000);
        });
        assertThat(observed.get().messages().get(0).content()).startsWith("message-5-");
        assertThat(observed.get().messages().toString()).doesNotContain("secret", "hidden");
        assertThat(observed.get().attributes()).containsEntry("invocationKind", "NEW_REQUEST");
    }

    @Test
    void taskCountProjectionDoesNotSplitSurrogatePair() {
        String text = "a".repeat(3999) + "\uD83D\uDE00";
        AtomicReference<TaskCountContext> observed = new AtomicReference<>();
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), context -> {
            observed.set(context);
            return TaskCountDecision.MULTIPLE;
        }, FIRST);
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(new ArrayList<>(List.of(new UserMessage(text))));
        inputs.setTools(new ArrayList<>());

        rail.beforeModelCall(context(FastIntentInvocationState.newRequest("余额"), inputs));

        String projected = observed.get().messages().get(0).content();
        assertThat(projected).hasSizeLessThanOrEqualTo(4000);
        assertThat(Character.isHighSurrogate(projected.charAt(projected.length() - 1))).isFalse();
    }

    @Test
    void ordinaryResumesAndMissingBindingSkipRecognition() {
        TaskCountRecognizer recognizer = c -> {
            throw new AssertionError("must skip");
        };
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), recognizer, FIRST);
        for (FastIntentInvocationKind kind : List.of(FastIntentInvocationKind.TASK_RESUME,
                FastIntentInvocationKind.REMOTE_RESULT_RESUME)) {
            rail.beforeModelCall(
                    context(new FastIntentInvocationState(kind, "余额", FastIntentCheckpoint.empty()), messages()));
        }
        rail.beforeModelCall(context(null, messages()));
    }

    @Test
    void matcherFailureNeverFallsBackOrDelegatesToSlowPath() {
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> TaskCountDecision.SINGLE,
                c -> {
                    throw new IllegalStateException("credential must not escape");
                });
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        rail.beforeModelCall(callback);
        assertThat(callback.consumeForceFinish().getResult()).containsEntry("code", "FAST_INTENT_FAILED");
    }

    @Test
    void normalUnmatchedWithoutFallbackReturnsFixedFailure() {
        FastIntentRail rail = new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> TaskCountDecision.SINGLE,
                c -> List.of());
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        rail.beforeModelCall(callback);
        assertThat(callback.consumeForceFinish().getResult()).containsEntry("code", "FAST_INTENT_UNMATCHED");
    }

    @Test
    void normalResultFinishesOnlyWithExactInvocationEvidence() {
        FastIntentResultRail rail = new FastIntentResultRail("fast-intent:");
        AgentCallbackContext foreign = context(pending(), result("fast-intent:foreign", "answer"));
        rail.afterToolCall(foreign);
        assertThat(foreign.hasForceFinishRequest()).isFalse();
        AgentCallbackContext callback = context(pending(), result("fast-intent:one", "answer"));
        rail.afterToolCall(callback);
        assertThat(callback.consumeForceFinish().getResult()).containsEntry("output", "answer");
    }

    @Test
    void interruptionAndBusinessFailureAreNotSuccess() {
        FastIntentResultRail rail = new FastIntentResultRail("fast-intent:");
        for (Object value : List.of(Map.of("ok", false), "{\"ok\":false}", Map.of("_interrupt", Map.of()),
                new RuntimeException())) {
            AgentCallbackContext callback = context(pending(), result("fast-intent:one", value));
            rail.afterToolCall(callback);
            assertThat(callback.hasForceFinishRequest()).isFalse();
        }
        AgentCallbackContext callback = context(pending(), result("fast-intent:one", null));
        rail.afterToolCall(callback);
        assertThat(callback.hasForceFinishRequest()).isFalse();
    }

    @Test
    void classifierRequiresNonNullInterruptAndRecognizesStringFalse() {
        FastIntentInvocationState state = pending();
        Map<String, Object> nullableInterrupt = new LinkedHashMap<>();
        nullableInterrupt.put("ok", true);
        nullableInterrupt.put("_interrupt", null);
        ToolCallInputs complete = result("fast-intent:one", nullableInterrupt);
        assertThat(FastIntentResultClassifier.classify(context(state, complete), complete, state))
                .isEqualTo(FastIntentResultClassifier.Kind.COMPLETE);

        for (Object failure : List.of(Map.of("ok", "false"), "{\"ok\":\"false\"}")) {
            ToolCallInputs failed = result("fast-intent:one", failure);
            assertThat(FastIntentResultClassifier.classify(context(state, failed), failed, state))
                    .isEqualTo(FastIntentResultClassifier.Kind.FAILURE);
        }
    }

    @Test
    void trustedControlReclassifiesOnceAndRejectsRepeatedTarget() {
        FastIntentInvocationState state = new FastIntentInvocationState(FastIntentInvocationKind.REMOTE_RESULT_RESUME,
                "第二轮", pending().checkpoint());
        state.expectControl("fast-intent:one", "control-1", "control");
        AgentCallbackContext callback = context(state, result("fast-intent:one", "control"));
        new FastIntentResultRail("fast-intent:").afterToolCall(callback);
        assertThat(callback.hasForceFinishRequest()).isFalse();
        assertThat(state.kind()).isEqualTo(FastIntentInvocationKind.TRUSTED_RECLASSIFICATION);
        assertThat(state.currentUserQuery()).isEqualTo("第二轮");
        assertThat(state.beginAttempt()).isTrue();
        assertThat(state.beginAttempt()).isFalse();
        assertThat(state.restoreQueryOnce()).isTrue();
        assertThat(state.restoreQueryOnce()).isFalse();
        assertThatThrownBy(() -> state.register("fast-intent:two", "balance"))
                .hasMessage("FAST_INTENT_REPEATED_TARGET");
        state.register("fast-intent:two", "transfer");
        FastIntentInvocationState resumed = new FastIntentInvocationState(FastIntentInvocationKind.REMOTE_RESULT_RESUME,
                "第三轮", state.checkpoint());
        resumed.expectControl("fast-intent:two", "control-2", "control");
        AgentCallbackContext repeated = context(resumed, result("fast-intent:two", "control"));
        new FastIntentResultRail("fast-intent:").afterToolCall(repeated);
        assertThat(repeated.consumeForceFinish().getResult()).containsEntry("code",
                "FAST_INTENT_RECLASSIFICATION_LIMIT");
    }

    @Test
    void crossThreadReclassificationPreservesTheNewToolOwnership() throws Exception {
        FastIntentInvocationState state = new FastIntentInvocationState(FastIntentInvocationKind.REMOTE_RESULT_RESUME,
                "第二轮", pending().checkpoint());
        state.expectControl("fast-intent:one", "control-1", "control");
        CountDownLatch updated = new CountDownLatch(1);
        var executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        try {
            var mutation = executor.submit(() -> {
                state.reclassify();
                state.register("fast-intent:two", "transfer");
                updated.countDown();
            });
            assertThat(updated.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(state.kind()).isEqualTo(FastIntentInvocationKind.TRUSTED_RECLASSIFICATION);
            assertThat(state.toolCallId()).isEqualTo("fast-intent:two");
            assertThat(state.owns("fast-intent:two")).isTrue();
            assertThat(state.checkpoint().toolCallId()).isEqualTo("fast-intent:two");
            mutation.get(2, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void binderIsIdempotentAcrossInstancesAndDisabledNeedsNoSpi() {
        FastIntentConfig disabled = new FastIntentConfig(false, "fast-intent:");
        new FastIntentDeepAgentBinder().bind(null, new FastIntentBinding(null, disabled, null, null, null));
        DeepAgent agent = new DeepAgent(null, DeepAgentConfig.builder().build(), null);
        Model model = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        agent.getAgent().getAbilityManager().add(ToolCard.builder().id("a2a_delegate").name("a2a_delegate").build());
        IntentSuite suite = suite();
        TaskCountRecognizer recognizer = c -> TaskCountDecision.SINGLE;
        FastIntentBinding binding = new FastIntentBinding(suite, FastIntentConfig.defaults(), model, recognizer, FIRST);
        new FastIntentDeepAgentBinder().bind(agent, binding);
        Model bridge = agent.getAgent().getLlm();
        new FastIntentDeepAgentBinder().bind(agent, binding);
        assertThat(agent.getAgent().getLlm()).isSameAs(bridge);
        FastIntentBinding conflicting = new FastIntentBinding(suite(), FastIntentConfig.defaults(), model, recognizer,
                FIRST);
        assertThatThrownBy(() -> new FastIntentDeepAgentBinder().bind(agent, conflicting))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void fastRailWrapsModelSelectedAtBoundary() {
        DeepAgent agent = new DeepAgent(null, DeepAgentConfig.builder().build(), null);
        Model selected = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        agent.getAgent().setLlm(selected);
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        callback.setAgent(agent.getAgent());
        new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> TaskCountDecision.SINGLE, FIRST)
                .beforeModelCall(callback);
        assertThat(agent.getAgent().getLlm()).isInstanceOfSatisfying(FastIntentModelBridge.class,
                bridge -> assertThat(bridge.delegate()).isSameAs(selected));
        assertThat(callback.getInputs()).isInstanceOfSatisfying(ModelCallInputs.class,
                inputs -> assertThat(inputs.getMessages()).hasSize(2));
    }

    @Test
    void missingModelFinishesWithTheExistingFailureCode() {
        DeepAgent agent = new DeepAgent(null, DeepAgentConfig.builder().build(), null);
        AgentCallbackContext callback = context(FastIntentInvocationState.newRequest("余额"), messages());
        callback.setAgent(agent.getAgent());
        new FastIntentRail(suite(), FastIntentConfig.defaults(), c -> TaskCountDecision.SINGLE, FIRST)
                .beforeModelCall(callback);
        assertThat(callback.consumeForceFinish().getResult()).containsEntry("code", "FAST_INTENT_MODEL_MISSING");
    }
}
