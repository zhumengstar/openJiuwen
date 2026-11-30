/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.hooks;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.common.HooksConfig;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.hooks.HookExecutor;
import com.openjiuwen.swarm.common.hooks.HookResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Agent Runtime bridge for Python-compatible user hooks.
 *
 * <p>All hooks matched by one event execute concurrently against the same input snapshot. Results are applied in
 * declared configuration order: a later mutation replaces an earlier mutation, but no hook observes a sibling's
 * mutation. Blocking stops result application immediately. An {@code approve} decision records explicit approval but
 * does not bypass the normal permission rail.
 *
 * <p>This Java adaptation runs before the Agent Runtime permission and security rails. Consequently, schema parsing,
 * workspace/path checks, and permission approval operate on the final rewritten tool name and arguments. This is an
 * intentional safety improvement over the Python priority while preserving hook matching and result ordering.
 *
 * @since 0.2.5
 */
public final class UserHookRail extends DeepAgentRail implements AutoCloseable {
    /** Priority above the Agent Runtime permission rail (90) and SecurityRail (80). */
    public static final int PRIORITY = 110;
    /** Runtime extra key used by Agent Runtime to skip a tool. */
    public static final String EXTRA_SKIP_TOOL = "_skip_tool";
    /** Blocking hook feedback. */
    public static final String EXTRA_HOOK_FEEDBACK = "_hook_feedback";
    /** Cumulative model-visible pre-tool context. */
    public static final String EXTRA_HOOK_ADDITIONAL_CONTEXT = "_hook_additional_context";
    /** Post-tool blocking feedback. */
    public static final String EXTRA_POST_TOOL_HOOK_FEEDBACK = "_post_tool_hook_feedback";
    /** Stop-hook feedback. */
    public static final String EXTRA_STOP_HOOK_FEEDBACK = "_stop_hook_feedback";
    /** Ordered, lossless callback representation of hook results. */
    public static final String EXTRA_HOOK_RESULTS = "_user_hook_results";

    private static final Logger LOG = LoggerFactory.getLogger(UserHookRail.class);

    private final HooksConfig.Config config;
    private final HookExecutor executor;

    /**
     * Create a rail using the standard bounded executor.
     *
     * @param config resolved hook configuration
     */
    public UserHookRail(HooksConfig.Config config) {
        this(config, new HookExecutor());
    }

    /**
     * Create a rail with an injected executor.
     *
     * @param config resolved hook configuration
     * @param executor hook executor
     */
    public UserHookRail(HooksConfig.Config config, HookExecutor executor) {
        this.config = config == null ? new HooksConfig.Config() : config;
        this.executor = executor == null ? new HookExecutor() : executor;
        setPriority(PRIORITY);
    }

    @Override
    public int priority() {
        return PRIORITY;
    }

    /** Run PreToolUse and apply block, input rewrite, approval metadata, and additional context. */
    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        ToolCallInputs inputs = toolInputs(context);
        if (inputs == null) {
            return;
        }
        String toolName = text(inputs.getToolName());
        List<Map<String, Object>> hooks = config.match(HooksConfig.HookEvent.PRE_TOOL_USE.wire(), toolName);
        if (hooks.isEmpty()) {
            return;
        }
        Map<String, Object> hookInput = baseInput("PreToolUse", context);
        hookInput.put("tool_name", toolName);
        hookInput.put("tool_input", inputs.getToolArgs());
        for (HookResult result : await(executor.runAll(hooks, hookInput, sessionId(context)))) {
            recordResult(context, "PreToolUse", result);
            if (result.isBlocking()) {
                blockTool(context, inputs, result);
                return;
            }
            applyMutation(inputs, result);
            appendExtra(context, EXTRA_HOOK_ADDITIONAL_CONTEXT, result.getAdditionalContext(), "\n");
        }
    }

    /** Run PostToolUse and append model-visible context to the typed tool result. */
    @Override
    public void afterToolCall(AgentCallbackContext context) {
        ToolCallInputs inputs = toolInputs(context);
        if (inputs == null) {
            return;
        }
        String toolName = text(inputs.getToolName());
        List<Map<String, Object>> hooks = config.match(HooksConfig.HookEvent.POST_TOOL_USE.wire(), toolName);
        if (hooks.isEmpty()) {
            return;
        }
        Map<String, Object> hookInput = baseInput("PostToolUse", context);
        hookInput.put("tool_name", toolName);
        hookInput.put("tool_input", inputs.getToolArgs());
        hookInput.put("tool_result", inputs.getToolResult());
        for (HookResult result : await(executor.runAll(hooks, hookInput, sessionId(context)))) {
            recordResult(context, "PostToolUse", result);
            if (result.isBlocking()) {
                context.getExtra().put(EXTRA_POST_TOOL_HOOK_FEEDBACK, result.getError());
                continue;
            }
            if (!result.getAdditionalContext().isEmpty()) {
                String updated = text(inputs.getToolResult()) + "\n[Hook 发现]: " + result.getAdditionalContext();
                inputs.setToolResult(updated);
                if (inputs.getToolMsg() instanceof ToolMessage toolMsg) {
                    toolMsg.setContent(updated);
                }
            }
        }
    }

    /** Run PostToolUseFailure. Hook failures remain observable in the callback result list. */
    @Override
    public void onToolException(AgentCallbackContext context) {
        ToolCallInputs inputs = toolInputs(context);
        if (inputs == null) {
            return;
        }
        String toolName = text(inputs.getToolName());
        List<Map<String, Object>> hooks = config.match(HooksConfig.HookEvent.POST_TOOL_USE_FAILURE.wire(), toolName);
        if (hooks.isEmpty()) {
            return;
        }
        Map<String, Object> hookInput = baseInput("PostToolUseFailure", context);
        hookInput.put("tool_name", toolName);
        hookInput.put("tool_input", inputs.getToolArgs());
        hookInput.put("error", context.getException() == null ? "" : text(context.getException().getMessage()));
        for (HookResult result : await(executor.runAll(hooks, hookInput, sessionId(context)))) {
            recordResult(context, "PostToolUseFailure", result);
        }
    }

    /** Run Stop after invocation and retain blocking feedback for the response adapter. */
    @Override
    public void afterInvoke(AgentCallbackContext context) {
        if (context == null) {
            return;
        }
        List<Map<String, Object>> hooks = config.match(HooksConfig.HookEvent.STOP.wire(), "");
        if (hooks.isEmpty()) {
            return;
        }
        Map<String, Object> hookInput = baseInput("Stop", context);
        Object finalResponse = context.getInputs() instanceof InvokeInputs inputs ? inputs.getResult() : null;
        hookInput.put("final_response", finalResponse);
        for (HookResult result : await(executor.runAll(hooks, hookInput, sessionId(context)))) {
            recordResult(context, "Stop", result);
            if (result.isBlocking()) {
                context.getExtra().put(EXTRA_STOP_HOOK_FEEDBACK, result.getError());
            }
        }
    }

    /** Release process and model-hook executor resources when the rail is unregistered. */
    @Override
    public void uninit(Object agent) {
        close();
    }

    /** Release process and model-hook executor resources. */
    @Override
    public void close() {
        executor.close();
    }

    private static ToolCallInputs toolInputs(AgentCallbackContext context) {
        if (context == null || !(context.getInputs() instanceof ToolCallInputs inputs)) {
            return null;
        }
        return inputs;
    }

    private static void applyMutation(ToolCallInputs inputs, HookResult result) {
        Map<String, Object> modified = result.getModifiedInput();
        if (modified == null) {
            return;
        }
        Map<String, Object> arguments = new LinkedHashMap<>(modified);
        Object toolName = arguments.remove(HookResult.TOOL_NAME_OVERRIDE_KEY);
        inputs.setToolArgs(arguments);
        ToolCall call = inputs.getToolCall() instanceof ToolCall tc ? tc : null;
        if (call != null) {
            try {
                call.setArguments(Json.MAPPER.writeValueAsString(arguments));
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("hook modified input could not be serialized", error);
            }
        }
        if (toolName != null && !String.valueOf(toolName).isBlank()) {
            String overriddenName = String.valueOf(toolName);
            inputs.setToolName(overriddenName);
            if (call != null) {
                call.setName(overriddenName);
            }
        }
    }

    private static void blockTool(AgentCallbackContext context, ToolCallInputs inputs, HookResult result) {
        context.getExtra().put(EXTRA_SKIP_TOOL, Boolean.TRUE);
        context.getExtra().put(EXTRA_HOOK_FEEDBACK, result.getError());
        inputs.setToolResult(result.getError());
        ToolCall call = inputs.getToolCall() instanceof ToolCall tc ? tc : null;
        String callId = call == null ? "" : text(call.getId());
        inputs.setToolMsg(ToolMessage.builder().content(result.getError()).toolCallId(callId).build());
        LOG.info("User hook blocked tool {}", inputs.getToolName());
    }

    @SuppressWarnings("unchecked")
    private static void recordResult(AgentCallbackContext context, String event, HookResult result) {
        Object current = context.getExtra().get(EXTRA_HOOK_RESULTS);
        List<Map<String, Object>> results;
        if (current instanceof List<?> list) {
            results = (List<Map<String, Object>>) list;
        } else {
            results = new ArrayList<>();
            context.getExtra().put(EXTRA_HOOK_RESULTS, results);
        }
        Map<String, Object> protocol = new LinkedHashMap<>(result.toProtocolMap());
        protocol.put("event", event);
        results.add(protocol);
    }

    private static void appendExtra(AgentCallbackContext context, String key, String value, String separator) {
        if (value == null || value.isEmpty()) {
            return;
        }
        String current = text(context.getExtra().get(key));
        context.getExtra().put(key, current.isEmpty() ? value : current + separator + value);
    }

    private static Map<String, Object> baseInput(String event, AgentCallbackContext context) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("event", event);
        result.put("session_id", sessionId(context));
        return result;
    }

    private static String sessionId(AgentCallbackContext context) {
        if (context == null || context.getSession() == null) {
            return "";
        }
        return text(context.getSession().getSessionId());
    }

    private static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().join();
        } catch (CompletionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            throw new IllegalStateException("user hook execution failed", cause);
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
