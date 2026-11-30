/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AgentCallbackManager;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.EventInputs;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.agents.swarm.providers.CodeRails;
import com.openjiuwen.swarm.common.HooksConfig;
import com.openjiuwen.swarm.common.hooks.HookExecutor;
import com.openjiuwen.swarm.common.hooks.HookResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

class UserHookRailTest {
    @TempDir
    private Path workspace;

    private FakeHookExecutor executor;
    private UserHookRail rail;

    @AfterEach
    void closeRail() {
        if (rail != null) {
            rail.close();
        } else if (executor != null) {
            executor.close();
        }
    }

    @Test
    void typedToolInputsAreMutatedAndResultContractIsPreserved() {
        HookResult first = HookResult.fromDecision(HookResult.DECISION_ALLOW, Map.of("first", true), "note");
        HookResult second = HookResult.fromDecision(HookResult.DECISION_APPROVE,
                Map.of(HookResult.TOOL_NAME_OVERRIDE_KEY, "safe_write", "path", "safe.txt"), "approved");
        rail = newRail(HooksConfig.HookEvent.PRE_TOOL_USE, "write_file", List.of(first, second));
        ToolCallInputs inputs = inputs("write_file", Map.of("path", "before.txt"));
        AgentCallbackContext context = context(inputs);

        rail.beforeToolCall(context);

        assertThat(inputs.getToolName()).isEqualTo("safe_write");
        assertThat(inputs.getToolArgs()).isEqualTo(Map.of("path", "safe.txt"));
        assertThat(((com.openjiuwen.core.foundation.llm.schema.ToolCall) inputs.getToolCall()).getName()).isEqualTo("safe_write");
        assertThat(((com.openjiuwen.core.foundation.llm.schema.ToolCall) inputs.getToolCall()).getArguments()).isEqualTo("{\"path\":\"safe.txt\"}");
        assertThat(context.getExtra()).containsEntry(UserHookRail.EXTRA_HOOK_ADDITIONAL_CONTEXT,
                "note\napproved");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) context.getExtra()
                .get(UserHookRail.EXTRA_HOOK_RESULTS);
        assertThat(results).extracting(result -> result.get("decision"))
                .containsExactly(HookResult.DECISION_ALLOW, HookResult.DECISION_APPROVE);
    }

    @Test
    void blockingHookProducesOneSyntheticToolMessageAndStopsLaterMutations() {
        HookResult block = HookResult.blocking("denied");
        HookResult neverApplied = HookResult.fromDecision(HookResult.DECISION_ALLOW, Map.of("changed", true), "");
        rail = newRail(HooksConfig.HookEvent.PRE_TOOL_USE, "write_file", List.of(block, neverApplied));
        ToolCallInputs inputs = inputs("write_file", Map.of("path", "before.txt"));
        AgentCallbackContext context = context(inputs);

        rail.beforeToolCall(context);

        assertThat(context.getExtra()).containsEntry(UserHookRail.EXTRA_SKIP_TOOL, true)
                .containsEntry(UserHookRail.EXTRA_HOOK_FEEDBACK, "denied");
        assertThat(inputs.getToolArgs()).isEqualTo(Map.of("path", "before.txt"));
        assertThat(((com.openjiuwen.core.foundation.llm.schema.ToolMessage) inputs.getToolMsg()).getToolCallId()).isEqualTo("call-1");
        assertThat(((com.openjiuwen.core.foundation.llm.schema.ToolMessage) inputs.getToolMsg()).getContent()).isEqualTo("denied");
    }

    @Test
    void postToolContextUpdatesTypedResultAndToolMessage() {
        rail = newRail(HooksConfig.HookEvent.POST_TOOL_USE, "read_file", List.of(HookResult.success("reviewed")));
        ToolCallInputs inputs = inputs("read_file", Map.of("path", "a.txt"));
        inputs.setToolResult("contents");
        inputs.setToolMsg(ToolMessage.builder().toolCallId("call-1").content("contents").build());

        rail.afterToolCall(context(inputs));

        assertThat(inputs.getToolResult()).isEqualTo("contents\n[Hook 发现]: reviewed");
        assertThat(((com.openjiuwen.core.foundation.llm.schema.ToolMessage) inputs.getToolMsg()).getContent()).isEqualTo("contents\n[Hook 发现]: reviewed");
    }

    @Test
    void postToolBlockingAndFailureResultsRemainObservable() {
        rail = newRail(HooksConfig.HookEvent.POST_TOOL_USE, "read_file", List.of(HookResult.blocking("stop")));
        ToolCallInputs inputs = inputs("read_file", Map.of("path", "a.txt"));
        AgentCallbackContext context = context(inputs);

        rail.afterToolCall(context);

        assertThat(context.getExtra()).containsEntry(UserHookRail.EXTRA_POST_TOOL_HOOK_FEEDBACK, "stop");
        rail.close();

        HookResult failure = HookResult.nonBlockingError("observer failed");
        rail = newRail(HooksConfig.HookEvent.POST_TOOL_USE_FAILURE, "read_file", List.of(failure));
        context = context(inputs("read_file", Map.of("path", "a.txt")));
        context.setException(new IllegalStateException("read failed"));

        rail.onToolException(context);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) context.getExtra()
                .get(UserHookRail.EXTRA_HOOK_RESULTS);
        assertThat(results).singleElement().satisfies(result -> assertThat(result)
                .containsEntry("event", "PostToolUseFailure")
                .containsEntry("outcome", HookResult.NON_BLOCKING_ERROR));
    }

    @Test
    void stopBlockingFeedbackUsesTypedInvokeResult() {
        rail = newRail(HooksConfig.HookEvent.STOP, "*", List.of(HookResult.blocking("continue later")));
        InvokeInputs inputs = new InvokeInputs();
        inputs.setResult(Map.of("answer", "done"));
        AgentCallbackContext context = context(inputs);

        rail.afterInvoke(context);

        assertThat(context.getExtra()).containsEntry(UserHookRail.EXTRA_STOP_HOOK_FEEDBACK, "continue later");
        assertThat(executor.invocations).isOne();
    }

    @Test
    void unmatchedToolDoesNotInvokeExecutor() {
        rail = newRail(HooksConfig.HookEvent.PRE_TOOL_USE, "write_file", List.of(HookResult.success()));

        rail.beforeToolCall(context(inputs("read_file", Map.of())));

        assertThat(executor.invocations).isZero();
    }

    @Test
    void priorityForcesMutationsBeforePermissionAndSecurityValidation() {
        HookResult mutation = HookResult.fromDecision(HookResult.DECISION_ALLOW,
                Map.of("path", "safe.txt"), "");
        rail = newRail(HooksConfig.HookEvent.PRE_TOOL_USE, "write_file", List.of(mutation));
        AtomicReference<Object> validatedArguments = new AtomicReference<>();
        DeepAgentRail validator = new DeepAgentRail() {
            {
                setPriority(90);
            }

            @Override
            public void beforeToolCall(AgentCallbackContext context) {
                validatedArguments.set(((ToolCallInputs) context.getInputs()).getToolArgs());
            }
        };
        AgentCallbackManager callbacks = new AgentCallbackManager("hook-order-test");
        callbacks.registerRail(validator, null);
        callbacks.registerRail(rail, null);
        AgentCallbackContext context = context(inputs("write_file", Map.of("path", "unsafe.txt")));

        callbacks.execute(AgentCallbackEvent.BEFORE_TOOL_CALL, context);

        assertThat(rail.priority()).isGreaterThan(90).isEqualTo(UserHookRail.PRIORITY);
        assertThat(validatedArguments.get()).isEqualTo(Map.of("path", "safe.txt"));
        assertThat(executor.invocations).isOne();
        callbacks.clear(null);
    }

    @Test
    void codeRailsBuildsReachableUserHookRail() {
        Map<String, Object> hook = Map.of("type", "command", "command_args", List.of("true"));
        Map<String, Object> section = Map.of("PreToolUse", List.of(Map.of("matcher", "*", "hooks", List.of(hook))));

        Object built = CodeRails.buildUserHooks(Map.of("hooks_section", section), null);

        assertThat(built).isInstanceOf(UserHookRail.class);
        ((UserHookRail) built).close();
    }

    private UserHookRail newRail(HooksConfig.HookEvent event, String matcher, List<HookResult> results) {
        executor = new FakeHookExecutor(workspace, results);
        Map<String, Object> hook = Map.of("type", "command", "command_args", List.of("true"));
        Map<String, List<HooksConfig.HookMatcher>> events = new LinkedHashMap<>();
        events.put(event.wire(), new ArrayList<>(List.of(new HooksConfig.HookMatcher(matcher, List.of(hook)))));
        return new UserHookRail(new HooksConfig.Config(events, false), executor);
    }

    private static ToolCallInputs inputs(String toolName, Map<String, Object> arguments) {
        ToolCall call = ToolCall.builder().id("call-1").name(toolName).arguments("{}").build();
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName(toolName);
        inputs.setToolArgs(arguments);
        return inputs;
    }

    private static AgentCallbackContext context(EventInputs inputs) {
        return AgentCallbackContext.builder().inputs(inputs).extra(new LinkedHashMap<>()).build();
    }

    private static final class FakeHookExecutor extends HookExecutor {
        private final List<HookResult> results;
        private int invocations;

        FakeHookExecutor(Path workspace, List<HookResult> results) {
            super((prompt, model, timeout) -> "", workspace);
            this.results = List.copyOf(results);
        }

        @Override
        public CompletableFuture<List<HookResult>> runAll(List<Map<String, Object>> configs,
                Map<String, Object> input, String sessionId) {
            invocations++;
            return CompletableFuture.completedFuture(results);
        }
    }
}
