/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.interrupt.ApproveResult;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.harness.schema.AgentMode;
import com.openjiuwen.swarm.common.Json;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * ConfirmInterruptRail with tool-specific confirmation copy for code mode.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/code/rails/code_confirm_interrupt_rail.py}.
 * Intercepts {@code switch_mode} and other sensitive control tools to prompt the
 * user for approval before execution.
 */
public class CodeConfirmInterruptRail extends BaseInterruptRail {

    private static final String SWITCH_MODE_EXIT_PLAN_MSG_CN =
            "[AgentModeRail] plan 模式下不能用 switch_mode 退出。"
                    + "请先调用 exit_plan_mode 提交计划，再在对话中回复「按计划实现」等批准执行；"
                    + "或使用 /mode code.normal 切换模式。";

    private static final String SWITCH_MODE_EXIT_PLAN_MSG_EN =
            "[AgentModeRail] switch_mode cannot exit plan mode. "
                    + "Call exit_plan_mode, then approve in chat (e.g. implement the plan), "
                    + "or use /mode code.normal.";

    /**
     * Create a code-mode confirm interrupt rail that intercepts the given tool names.
     *
     * @param toolNames tool names to intercept
     */
    public CodeConfirmInterruptRail(Iterable<String> toolNames) {
        super(toCollection(toolNames));
        setPriority(80);
    }

    private static java.util.Collection<String> toCollection(Iterable<String> names) {
        java.util.List<String> result = new java.util.ArrayList<>();
        if (names != null) {
            names.forEach(result::add);
        }
        return result;
    }

    public InterruptDecision resolveInterrupt(
            com.openjiuwen.harness.rails.CallbackContext ctx, Object toolCall, Object userInput,
            Map<String, Object> autoConfirmConfig) {
        ToolCall typedToolCall = toolCall instanceof ToolCall tc ? tc : null;

        // Block switch_mode → normal/auto when the agent is in plan mode
        RejectResult earlyReject = rejectSwitchModeExitInPlan(ctx, typedToolCall);
        if (earlyReject != null) {
            return earlyReject;
        }

        // First call — show confirmation dialog
        if (userInput == null && typedToolCall != null) {
            String toolName = typedToolCall.getName() != null ? typedToolCall.getName() : "";
            Map<String, Object> toolArgs = parseToolArgs(typedToolCall);
            String message = buildConfirmInterruptMessage(toolName, toolArgs);
            return new InterruptResult(new InterruptRequest(message, getPayloadSchema(),
                    getAutoConfirmKey(typedToolCall)));
        }

        // Resume — delegate to the base ConfirmInterruptRail logic
        if (userInput != null) {
            String value = String.valueOf(userInput).trim().toLowerCase(Locale.ROOT);
            if ("false".equals(value) || "no".equals(value) || "reject".equals(value)) {
                return new RejectResult("Rejected by user");
            }
            return new ApproveResult();
        }
        return new InterruptResult(new InterruptRequest("confirm tool call", new HashMap<>(), null));
    }

    /**
     * Reject switch_mode calls that try to exit plan mode (target normal or auto).
     *
     * @param ctx      callback context
     * @param toolCall current tool call
     * @return reject decision, or null when the call should proceed normally
     */
    private RejectResult rejectSwitchModeExitInPlan(
            com.openjiuwen.harness.rails.CallbackContext ctx, ToolCall toolCall) {
        if (toolCall == null || !"switch_mode".equals(toolCall.getName())) {
            return null;
        }
        DeepAgent deepAgent = ctx == null ? null : ctx.getAgent();
        if (deepAgent == null) {
            return null;
        }
        AgentMode currentMode = deepAgent.getCurrentMode();
        if (currentMode != AgentMode.PLAN) {
            return null;
        }
        Map<String, Object> args = parseToolArgs(toolCall);
        String target = stringValue(args.get("mode"));
        if (target == null || target.isBlank()) {
            target = stringValue(args.get("target_mode"));
        }
        if (target != null) {
            target = target.trim();
        }
        if (!"normal".equals(target) && !"auto".equals(target)) {
            return null;
        }
        String language = detectLanguage(deepAgent);
        String msg = "en".equals(language) ? SWITCH_MODE_EXIT_PLAN_MSG_EN : SWITCH_MODE_EXIT_PLAN_MSG_CN;
        return new RejectResult(Map.of("error", msg));
    }

    /**
     * Parse tool-call arguments (a JSON string) into a map.
     *
     * @param toolCall tool call
     * @return parsed arguments map (never null)
     */
    private static Map<String, Object> parseToolArgs(ToolCall toolCall) {
        if (toolCall == null) {
            return new HashMap<>();
        }
        String raw = toolCall.getArguments();
        if (raw == null || raw.isBlank()) {
            return new HashMap<>();
        }
        try {
            Map<String, Object> parsed = Json.parseMap(raw);
            return parsed != null ? parsed : new HashMap<>();
        } catch (Exception ignored) {
            return new HashMap<>();
        }
    }

    /**
     * Detect the agent's configured language ("cn" or "en").
     */
    private static String detectLanguage(DeepAgent deepAgent) {
        if (deepAgent != null && deepAgent.getWorkspace() != null) {
            String lang = deepAgent.getWorkspace().getLanguage();
            if ("en".equalsIgnoreCase(lang)) {
                return "en";
            }
        }
        return "cn";
    }

    /**
     * Get the payload schema for the current rail request.
     */
    private Map<String, Object> getPayloadSchema() {
        return new HashMap<>();
    }

    /**
     * Derive an auto-confirm key from the tool call.
     */
    private String getAutoConfirmKey(ToolCall toolCall) {
        if (toolCall != null && toolCall.getName() != null) {
            return toolCall.getName();
        }
        return null;
    }

    private static String stringValue(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    /**
     * Format tool arguments as a JSON preview string (truncated to 800 chars).
     */
    private static String formatArgsPreview(Map<String, Object> toolArgs) {
        if (toolArgs == null || toolArgs.isEmpty()) {
            return "";
        }
        try {
            String json = Json.stringifyPretty(toolArgs);
            return json.length() > 800 ? json.substring(0, 800) : json;
        } catch (Exception e) {
            String str = String.valueOf(toolArgs);
            return str.length() > 800 ? str.substring(0, 800) : str;
        }
    }

    /**
     * Build a descriptive confirmation prompt for the frontend.
     *
     * @param toolName tool name
     * @param toolArgs tool arguments (may be null)
     * @return formatted markdown confirmation message
     */
    public static String buildConfirmInterruptMessage(String toolName, Map<String, Object> toolArgs) {
        Map<String, Object> args = toolArgs != null ? toolArgs : new HashMap<>();
        if ("switch_mode".equals(toolName)) {
            String targetMode = stringValue(args.get("mode"));
            if (targetMode == null || targetMode.isBlank()) {
                targetMode = stringValue(args.get("target_mode"));
            }
            if (targetMode != null) {
                targetMode = targetMode.trim();
            }
            String action;
            if ("plan".equals(targetMode)) {
                action = "enter plan mode (read-only planning phase)";
            } else if ("normal".equals(targetMode) || "auto".equals(targetMode)) {
                action = "exit plan mode and return to execution";
            } else {
                action = "switch agent mode to `" + (targetMode != null ? targetMode : "unknown") + "`";
            }
            StringBuilder lines = new StringBuilder();
            lines.append("**Agent wants to ").append(action).append("**\n\n");
            lines.append("Tool: `switch_mode`\n");
            if (targetMode != null && !targetMode.isBlank()) {
                lines.append("Target mode: `").append(targetMode).append("`\n");
            }
            lines.append("\nApprove to let the agent continue with this mode change.");
            return lines.toString();
        }

        StringBuilder lines = new StringBuilder();
        lines.append("**Tool `").append(toolName).append("` requires your approval**\n\n");
        lines.append("The agent is waiting for you to allow or reject this action.");
        String preview = formatArgsPreview(args);
        if (!preview.isEmpty() && !"{}".equals(preview)) {
            lines.append("\n\nArguments:\n```json\n").append(preview).append("\n```");
        }
        return lines.toString();
    }
}
