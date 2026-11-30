/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.AgentModeRail;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.schema.AgentMode;
import com.openjiuwen.harness.tools.ToolOutput;
import com.openjiuwen.swarm.agents.harness.code.prompt.PlanApproval;
import com.openjiuwen.swarm.common.Json;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AgentModeRail variant for jiuwenswarm code mode.
 *
 * <p>Plan approval is handled by {@link PlanApprovalInterruptRail} which intercepts
 * {@code exit_plan_mode} with an immediate approval dialog (aligned with Claude Code).
 * Mode restoration happens inside {@code ExitPlanModeTool.invoke()} on approval.
 *
 * <p>This rail handles:
 * <ul>
 *   <li>Blocking {@code switch_mode} from exiting plan mode</li>
 *   <li>Blocking non-git write operations via bash in plan mode</li>
 *   <li>Fixing mode restoration on user rejection (parent bug)</li>
 *   <li>Compacting {@code exit_plan_mode} results (dropping the echoed plan body)</li>
 *   <li>Web deferred-execution: finish the turn after plan exit when the
 *       {@code plan_execute} marker is set</li>
 * </ul>
 *
 * <p>Translation of {@code CodeAgentModeRail} from
 * {@code jiuwenswarm/agents/harness/code/rails/code_agent_mode_rail.py}.
 */
public class CodeAgentModeRail extends AgentModeRail {

    private static final Logger LOGGER = LoggerFactory.getLogger(CodeAgentModeRail.class);

    private volatile DeepAgent owningAgent;

    /**
     * Regex matching non-git write operations in bash commands.
     */
    private static final Pattern NON_GIT_WRITE_RE = Pattern.compile(
            "\\b(mkdir|touch|mv|cp|chmod|chown|dd|tee|wget|curl\\s+.*\\s*-[a-zA-Z]*O)\\b"
                    + "|\\brm\\s+(-[a-zA-Z]*[rf]|/|[~.])"
                    + "|\\b(7z|tar|zip|unzip|gzip|gunzip)\\s+"
                    + "|>\\s*\\S"
                    + "|>>");

    private static final String EXIT_PLAN_NOTIFICATION_OPENING = "<system-reminder>";

    // Fallback markers used when openjiuwen exit_plan_mode templates are unavailable.
    private static final String[] FALLBACK_EXIT_PLAN_RESULT_OPENINGS = {"Plan mode ended", "规划模式已结束"};
    private static final String[] FALLBACK_EXIT_PLAN_BODY_HEADINGS = {"## Plan:", "## 计划："};

    // Derived at class init (fallbacks for risk 9 — openjiuwen templates not directly importable).
    private static final String[] EXIT_PLAN_RESULT_OPENINGS = FALLBACK_EXIT_PLAN_RESULT_OPENINGS;
    private static final String[] EXIT_PLAN_BODY_HEADINGS = FALLBACK_EXIT_PLAN_BODY_HEADINGS;

    /**
     * Create a code-mode agent rail with default allowed tools.
     */
    public CodeAgentModeRail() {
        super();
    }

    /**
     * Create a code-mode agent rail with a custom allowed-tools whitelist.
     *
     * @param allowedTools allowed tool names in plan mode
     */
    public CodeAgentModeRail(Set<String> allowedTools) {
        super(allowedTools);
    }

    /** Keep a typed reference to the agent bound by the public Core rail lifecycle. */
    @Override
    public void init(DeepAgent agent) {
        super.init(agent);
        owningAgent = agent;
    }

    /** Release the typed owner when the rail is detached. */
    @Override
    public void uninit(DeepAgent agent) {
        try {
            super.uninit(agent);
        } finally {
            owningAgent = null;
        }
    }

    /**
     * Enforce plan-mode write blocks beyond the parent git-only guard.
     */
    @Override
    public void beforeToolCall(CallbackContext ctx) {
        if (ctx == null) {
            return;
        }
        DeepAgent deepAgent = owningAgent;
        if (deepAgent == null) {
            return;
        }
        AgentMode planState = deepAgent.getCurrentMode();
        String toolName = text(ctx.get("tool_name"));

        // Block switch_mode → normal/auto in plan mode
        if (planState == AgentMode.PLAN && "switch_mode".equals(toolName)) {
            String target = parseSwitchModeTarget(ctx);
            if ("normal".equals(target) || "auto".equals(target)) {
                String language = detectLanguage(deepAgent);
                String msg;
                if ("en".equals(language)) {
                    msg = "[AgentModeRail] switch_mode cannot exit plan mode. "
                            + "Call exit_plan_mode to submit your plan for approval.";
                } else {
                    msg = "[AgentModeRail] plan 模式下不能用 switch_mode 退出。"
                            + "请先调用 exit_plan_mode 提交计划等待审批。";
                }
                rejectTool(ctx, msg);
                return;
            }
        }

        // Delegate to parent for standard plan-mode enforcement
        super.beforeToolCall(ctx);
        if (Boolean.TRUE.equals(ctx.get("_skip_tool"))) {
            return;
        }

        // Block non-git write operations in bash during plan mode
        if (planState != AgentMode.PLAN) {
            return;
        }
        if ("bash".equals(toolName)) {
            String command = extractBashCommand(ctx);
            if (NON_GIT_WRITE_RE.matcher(command).find()) {
                String language = detectLanguage(deepAgent);
                String msg;
                if ("en".equals(language)) {
                    msg = "[AgentModeRail] Write operations are blocked in plan mode ('" + command + "').";
                } else {
                    msg = "[AgentModeRail] plan 模式下禁止写操作（'" + command + "'）。";
                }
                rejectTool(ctx, msg);
            }
        }
    }

    /**
     * Override parent to fix mode restoration on user rejection.
     *
     * <p>The parent {@code AgentModeRail.afterToolCall()} unregisters the task tool
     * when exit_plan_mode runs. We add:
     * <ul>
     *   <li>Checking {@code _plan_rejected} instead of {@code _skip_tool} (which is popped)</li>
     *   <li>Supplement mode restoration when the plan was empty</li>
     *   <li>Compacting the exit_plan_mode result to drop the echoed plan body</li>
     *   <li>Finishing the turn when Web deferred execution is requested</li>
     * </ul>
     */
    @Override
    public void afterToolCall(CallbackContext ctx) {
        if (ctx == null) {
            return;
        }
        DeepAgent deepAgent = owningAgent;
        if (deepAgent == null) {
            return;
        }
        String toolName = text(ctx.get("tool_name"));
        boolean rejected = ctx.get("_plan_rejected") != null;
        boolean executed = exitPlanToolExecuted(ctx.get("tool_result"));

        // Segment 1: register / unregister task_tool (same as parent)
        if ("enter_plan_mode".equals(toolName) && !rejected) {
            // Parent already handles task tool registration in its afterToolCall
        } else if ("exit_plan_mode".equals(toolName) && !rejected && executed) {
            // Parent already handles task tool unregistration
        }

        if (!"exit_plan_mode".equals(toolName) || rejected || !executed) {
            // Call parent for standard cleanup (it checks _skip_tool which is popped by now)
            super.afterToolCall(ctx);
            return;
        }

        // Call parent first for task tool unregistration
        super.afterToolCall(ctx);

        // Segment 2: supplement mode restoration (PARENT BUG FIXED)
        // Only restore when the tool was NOT rejected — i.e. it actually executed
        // but the plan was empty (ExitPlanModeTool.invoke() returns early without
        // calling restore_mode_after_plan_exit).
        if (deepAgent.getCurrentMode() == AgentMode.PLAN) {
            try {
                deepAgent.setMode(AgentMode.NORMAL);
                LOGGER.info("Restored code agent mode after an empty plan exit");
            } catch (Exception exc) {
                LOGGER.warn("Failed to restore code agent mode after plan exit", exc);
            }
        }

        // Segment 3: drop the plan body the tool echoes back.
        compactExitPlanResult(ctx);

        // Segment 4: Web splits execution off into its own turn.
        if (ctx.get(PlanApproval.PLAN_EXECUTE_CTX_KEY) != null) {
            ctx.put("force_finish", Boolean.TRUE);
            ctx.put("force_finish_result", Map.of("output", "", "result_type", "answer"));
            LOGGER.info("Plan approved for deferred execution; finishing the current turn");
        }
    }

    /**
     * True when {@code ExitPlanModeTool.invoke()} actually produced a result.
     */
    private static boolean exitPlanToolExecuted(Object result) {
        if (!(result instanceof String str)) {
            return false;
        }
        String head = str.strip();
        for (String opening : EXIT_PLAN_RESULT_OPENINGS) {
            if (head.startsWith(opening)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Strip the echoed plan body out of the {@code exit_plan_mode} result.
     */
    private static void compactExitPlanResult(CallbackContext ctx) {
        Object resultObj = ctx.get("tool_result");
        if (!(resultObj instanceof String result)) {
            return;
        }
        int bodyAt = -1;
        for (String heading : EXIT_PLAN_BODY_HEADINGS) {
            int found = result.indexOf(heading);
            if (found == -1) {
                continue;
            }
            if (bodyAt == -1 || found < bodyAt) {
                bodyAt = found;
            }
        }
        if (bodyAt == -1) {
            return;
        }
        int notificationAt = result.lastIndexOf(EXIT_PLAN_NOTIFICATION_OPENING);
        String head = result.substring(0, bodyAt).strip();
        String tail = notificationAt > bodyAt ? result.substring(notificationAt) : "";
        String compacted = !tail.isEmpty() ? head + "\n\n" + tail : head;

        ctx.put("tool_result", compacted);
        Object toolMessage = ctx.get("tool_msg");
        if (toolMessage instanceof ToolMessage toolMsg) {
            toolMsg.setContent(compacted);
        }
        LOGGER.debug("Compacted exit_plan_mode result from {} to {} characters",
                result.length(), compacted.length());
    }

    /**
     * Parse the target mode from a switch_mode tool-call.
     */
    private static String parseSwitchModeTarget(CallbackContext ctx) {
        Object toolCallValue = ctx.get("tool_call");
        ToolCall toolCall = toolCallValue instanceof ToolCall value ? value : null;
        Object raw = null;
        if (toolCall != null) {
            raw = toolCall.getArguments();
        }
        if (raw == null) {
            raw = ctx.get("tool_args");
        }
        Map<String, Object> args = new HashMap<>();
        if (raw instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            args = typed;
        } else if (raw instanceof String s && !s.isBlank()) {
            try {
                Map<String, Object> parsed = Json.parseMap(s);
                if (parsed != null) {
                    args = parsed;
                }
            } catch (Exception ignored) {
                // leave args empty
            }
        }
        Object mode = args.get("mode");
        if (mode == null) {
            mode = args.get("target_mode");
        }
        return mode != null ? String.valueOf(mode).strip() : "";
    }

    /**
     * Extract the bash command from tool-call arguments.
     */
    private static String extractBashCommand(CallbackContext ctx) {
        Object argsObj = ctx.get("tool_args");
        if (argsObj instanceof Map<?, ?> map) {
            Object cmd = map.get("command");
            if (cmd == null) {
                cmd = map.get("cmd");
            }
            return cmd != null ? String.valueOf(cmd) : "";
        }
        if (argsObj instanceof String s) {
            try {
                Map<String, Object> parsed = Json.parseMap(s);
                if (parsed != null) {
                    Object cmd = parsed.get("command");
                    if (cmd == null) {
                        cmd = parsed.get("cmd");
                    }
                    return cmd != null ? String.valueOf(cmd) : "";
                }
            } catch (Exception ignored) {
                // fall through
            }
        }
        return "";
    }

    /**
     * Reject a tool call by setting skip_tool + tool_result + tool_msg.
     */
    private static void rejectTool(CallbackContext ctx, String msg) {
        ctx.put("_skip_tool", Boolean.TRUE);
        ctx.put("tool_result", msg);
        String toolCallId = ctx.get("tool_call") instanceof ToolCall toolCall ? toolCall.getId() : "";
        ctx.put("tool_msg", ToolMessage.builder().content(msg).toolCallId(toolCallId).build());
        ctx.reject(msg);
    }

    /**
     * Detect the agent's configured language.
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

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

}
