/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.security.PermissionResult;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.swarm.agents.tools.CommandRiskClassifier;
import com.openjiuwen.swarm.common.Config;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/** Permission rail that honors resumed WebUI approval answers before re-evaluating policy. */
public final class SwarmPermissionRail extends BaseInterruptRail {
    public static final String EXTERNAL_SCRIPT_TOOL = "run_external_script";
    public static final String COMMAND_TOOL = "bash";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Supplier<Map<String, Object>> permissionsSupplier;
    private final Path fallbackWorkspaceRoot;

    public SwarmPermissionRail(Map<String, Object> permissions, Path workspaceRoot) {
        super(interceptedTools(permissions));
        Map<String, Object> normalized = permissions == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(permissions);
        Map<String, Object> snapshot = Map.copyOf(normalized);
        this.permissionsSupplier = () -> snapshot;
        this.fallbackWorkspaceRoot = workspaceRoot.toAbsolutePath().normalize();
    }

    /** Create a rail that observes WebUI permission changes without rebuilding an Agent runtime. */
    public SwarmPermissionRail(Path workspaceRoot) {
        super(interceptedTools(Map.of()));
        this.permissionsSupplier = SwarmPermissionRail::configuredPermissions;
        this.fallbackWorkspaceRoot = workspaceRoot.toAbsolutePath().normalize();
    }

    /**
     * Runtime-dispatch resolver for the 0.1.17 interrupt framework.
     *
     * <p>BaseInterruptRail registers the runtime-variant {@code beforeToolCall} hook,
     * so the DeepAgentRail adapter never forwards to the CallbackContext override and
     * this resolver is the only gating that runs on the real dispatch path. It reuses
     * the harness-variant gating by translating the native context once and reading
     * the decision back from the harness side effects (rejection / skip flag), which
     * keeps the two entry points behaviorally identical.
     */
    @Override
    protected InterruptDecision resolveInterrupt(
            com.openjiuwen.core.singleagent.rail.AgentCallbackContext context, ToolCall toolCall, Object userInput) {
        com.openjiuwen.harness.rails.CallbackContext callback = toCallbackContext(context);
        beforeToolCall(callback);
        if (callback.isRejected()) {
            return reject(callback.get("tool_result"),
                    callback.get("tool_msg") instanceof com.openjiuwen.core.foundation.llm.schema.ToolMessage message
                            ? message : null);
        }
        if (Boolean.TRUE.equals(callback.get("_skip_tool"))) {
            return interrupt(callback.get("tool_result")
                    instanceof com.openjiuwen.core.singleagent.interrupt.ToolInterruptException interruptedException
                    ? interruptedException.getRequest()
                    : new InterruptRequest("Please approve or reject?", Map.of(), toolCall.getName()));
        }
        return approve();
    }

    @Override
    public void beforeToolCall(com.openjiuwen.harness.rails.CallbackContext ctx) {
        // The DeepAgentRail adapter translates the runtime AgentCallbackContext into
        // this CallbackContext (tool_call/tool_name/tool_args/tool_result/tool_msg +
        // extra entries) and copies back extra values and tool-input rewrites after
        // the hook returns (mirrors Python's interrupt_base.before_tool_call).
        if (ctx == null) {
            return;
        }
        Object toolNameObj = ctx.get("tool_name");
        String toolName = toolNameObj == null ? "" : String.valueOf(toolNameObj);
        if (toolName.isEmpty() || !getTools().contains(toolName)) {
            return;
        }
        Object userInput = ctx.get(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY);
        Map<String, Object> arguments = toolArguments(ctx.get("tool_args"));
        if (COMMAND_TOOL.equals(toolName)) {
            String prohibited = CommandRiskClassifier.prohibitedReason(String.valueOf(
                    arguments.getOrDefault("command", "")));
            if (!prohibited.isEmpty()) {
                rejectWith(ctx, toolName, prohibited);
                return;
            }
        }
        if (userInput instanceof com.openjiuwen.core.session.interaction.InteractiveInput interactive) {
            userInput = interactive.getUserInputs();
        }
        if (userInput instanceof Map<?, ?> answers) {
            Object call = ctx.get("tool_call");
            userInput = call instanceof ToolCall toolCall ? answers.get(toolCall.getId()) : null;
        }
        if (rejected(userInput)) {
            rejectWith(ctx, toolName, "Rejected by user");
            return;
        }
        Map<String, Object> permissions = permissionsSupplier.get();
        if (Boolean.TRUE.equals(permissions.get("enabled"))) {
            PermissionResult result = permissionEngine(permissions).checkPermission(toolName, arguments);
            List<String> commandRisks = COMMAND_TOOL.equals(toolName)
                    ? CommandRiskClassifier.labels(arguments) : List.of();
            if (!commandRisks.isEmpty() && result.getPermission() == PermissionLevel.ALLOW) {
                result = new PermissionResult(PermissionLevel.ASK,
                        "command-risk:" + String.join(",", commandRisks), null);
            }
            if (result.getPermission() == PermissionLevel.ALLOW) {
                return;
            }
            if (result.getPermission() == PermissionLevel.DENY) {
                rejectWith(ctx, toolName, "Permission denied for tool: " + toolName);
                return;
            }
            if (userInput != null && approved(userInput)) {
                return;
            }
            // Core 0.1.16 logs callback exceptions and continues. Express the
            // interruption as a skipped tool result so no side effect can run.
            ctx.put("_skip_tool", true);
            ctx.put("tool_result", new com.openjiuwen.core.singleagent.interrupt.ToolInterruptException(
                    buildInterruptRequest(toolName, result.getMatchedRule(), commandRisks),
                    ctx.get("tool_call") instanceof ToolCall call ? call : null));
        }
    }

    private static void rejectWith(com.openjiuwen.harness.rails.CallbackContext ctx, String toolName,
            String message) {
        ctx.reject(message);
        Map<String, Object> result = Map.of("success", false,
                "error", Map.of("code", "PERMISSION_DENIED", "message", message));
        ctx.put("tool_result", result);
        if (ctx.get("tool_call") instanceof ToolCall call) {
            ctx.put("tool_msg", new com.openjiuwen.core.foundation.llm.schema.ToolMessage(
                    com.openjiuwen.swarm.common.Json.stringify(result), call.getId(), toolName));
        }
    }

    private InterruptRequest buildInterruptRequest(String toolName, String matchedRule,
            List<String> commandRisks) {
        Map<String, Object> interruptContext = new LinkedHashMap<>();
        interruptContext.put("source", "permission_interrupt");
        interruptContext.put("tool_name", toolName);
        interruptContext.put("matched_rule", matchedRule == null ? "" : matchedRule);
        interruptContext.put("risk_categories", commandRisks);
        InterruptRequest request = new InterruptRequest();
        request.setMessage("Permission approval required for tool: " + toolName);
        request.putExtraField("context", interruptContext);
        return request;
    }

    private static java.util.Collection<String> interceptedTools(Map<String, Object> permissions) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        names.add(EXTERNAL_SCRIPT_TOOL);
        names.add(COMMAND_TOOL);
        if (permissions != null && Boolean.TRUE.equals(permissions.get("enabled"))
                && permissions.get("tools") instanceof Map<?, ?> tools) {
            tools.keySet().stream().map(String::valueOf).filter(name -> !name.isBlank()).forEach(names::add);
        }
        return names;
    }

    private static Map<String, Object> toolArguments(Object rawArguments) {
        if (rawArguments instanceof Map<?, ?> values) {
            return stringKeyMap(values);
        }
        if (rawArguments instanceof String json && !json.isBlank()) {
            try {
                Map<?, ?> values = MAPPER.readValue(json, new TypeReference<Map<String, Object>>() { });
                return stringKeyMap(values);
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        return Map.of();
    }

    private static Map<String, Object> stringKeyMap(Map<?, ?> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        values.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static boolean approved(Object value) {
        if (value instanceof Boolean decision) {
            return decision;
        }
        String normalized = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return java.util.Set.of("true", "yes", "approve", "allow", "approved", "允许", "同意").contains(normalized);
    }

    private static boolean rejected(Object value) {
        if (value instanceof Boolean decision) {
            return !decision;
        }
        return value instanceof String text && java.util.Set.of("false", "no", "reject", "deny", "denied",
                "拒绝", "不同意").contains(text.strip().toLowerCase(Locale.ROOT));
    }

    private PermissionEngine permissionEngine(Map<String, Object> permissions) {
        String scopedRoot = CwdContext.getTenantRoot();
        Path workspaceRoot = scopedRoot == null || scopedRoot.isBlank()
                ? fallbackWorkspaceRoot : Path.of(scopedRoot).toAbsolutePath().normalize();
        return new PermissionEngine(permissions, null, null, workspaceRoot);
    }

    private static Map<String, Object> configuredPermissions() {
        Object value = Config.getConfig().get("permissions");
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> configured) {
            configured.forEach((key, item) -> result.put(String.valueOf(key), item));
        }
        result.putIfAbsent("enabled", true);
        return Map.copyOf(result);
    }
}
