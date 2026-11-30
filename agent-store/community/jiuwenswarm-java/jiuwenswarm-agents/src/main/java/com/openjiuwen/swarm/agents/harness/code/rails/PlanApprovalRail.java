/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.rails;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.schema.AgentMode;
import com.openjiuwen.swarm.agents.harness.code.prompt.PlanApproval;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Rail that manages the plan-approval lifecycle.
 *
 * <p>Priority 76 — runs after AgentModeRail (85) and ConfirmInterruptRail so that
 * the tool has already executed and its result is available.
 *
 * <p>Translation of {@code PlanApprovalRail} from
 * {@code jiuwenswarm/agents/harness/code/rails/code_plan_approval_rail.py}.
 */
public class PlanApprovalRail extends DeepAgentRail {

    private static final Logger LOGGER = Logger.getLogger(PlanApprovalRail.class.getName());

    /**
     * Map of language → pending-exit result prefix.
     */
    public static final Map<String, String> PENDING_EXIT_RESULT_PREFIX = Map.of(
            "cn", "计划已提交，等待用户确认。\n计划文件：{plan_path}\n\n## 计划：\n",
            "en", "Plan submitted for your review.\nPlan file: {plan_path}\n\n## Plan:\n");

    private DeepAgent agent;

    /**
     * Create the plan-approval rail.
     */
    public PlanApprovalRail() {
        setPriority(76);
    }

    @Override
    public void init(Object agentObj) {
        if (agentObj instanceof DeepAgent deepAgent) {
            this.agent = deepAgent;
        }
    }

    @Override
    public void uninit(Object agentObj) {
        this.agent = null;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        // No-op — this rail only observes tool calls.
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        // No-op — this rail only observes tool calls.
    }

    /**
     * Detect {@code exit_plan_mode} and store pending-approval state.
     *
     * <p>Also appends a pending-approval text marker as a fallback so text-only
     * channels (e.g. IM bridges) still see guidance on how to approve/reject the
     * plan.
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        if (!"exit_plan_mode".equals(inputs.getToolName())) {
            return;
        }
        if (ctx.getExtra().get("_skip_tool") != null) {
            return;
        }
        // ConfirmInterrupt hook may skip tool execution; don't enter pending state.
        if (inputs.getToolResult() == null) {
            return;
        }

        DeepAgent deepAgent = this.agent;
        if (deepAgent == null) {
            LOGGER.warning("[PlanApprovalRail] agent is null, skipping");
            return;
        }

        String language = detectLanguage(deepAgent);

        // 1. Extract plan content from tool result
        String resultText = "";
        ToolMessage toolMsg = (ToolMessage) inputs.getToolMsg();
        if (toolMsg != null && toolMsg.getContent() != null) {
            resultText = String.valueOf(toolMsg.getContent());
        }
        if (resultText.isEmpty()) {
            Object toolResult = inputs.getToolResult();
            resultText = toolResult != null ? String.valueOf(toolResult) : "";
        }

        // 2. Extract plan body (strip prefix metadata)
        String planContent = extractPlanBody(resultText);

        // 3. Load plan metadata via agent
        Path planPath = deepAgent.getPlanFilePath();
        String planPathStr = planPath != null ? planPath.toString() : "";

        // Safety net: if the tool prematurely restored normal mode, re-enter plan mode.
        if (deepAgent.getCurrentMode() != AgentMode.PLAN) {
            deepAgent.setMode(AgentMode.PLAN);
            LOGGER.warning("[PlanApprovalRail] Re-entered plan mode after premature exit restore");
        }

        if (planContent.isEmpty() && !planPathStr.isEmpty()) {
            try {
                Path planFile = Path.of(planPathStr);
                if (Files.isRegularFile(planFile)) {
                    planContent = Files.readString(planFile).strip();
                }
            } catch (Exception ignored) {
                planContent = "";
            }
        }
        if (planContent.isEmpty()) {
            LOGGER.warning("[PlanApprovalRail] no plan content extracted from exit_plan_mode result");
            planContent = "(plan content unavailable)";
        }

        // 4. Build and store approval state
        PlanApprovalState approvalState = new PlanApprovalState(
                true, "", planContent, planPathStr);
        ctx.getExtra().put("_plan_approval_state", approvalState);
        LOGGER.info("[PlanApprovalRail] exit_plan_mode detected, pending approval set for plan "
                + approvalState.getPlanSlug());

        // 5. Rewrite tool_result + append chat guidance marker
        String marker = PlanApproval.PENDING_APPROVAL_MARKER.get(language);
        if (marker == null) {
            marker = PlanApproval.PENDING_APPROVAL_MARKER.get("cn");
        }
        if (toolMsg != null && toolMsg.getContent() != null) {
            toolMsg.setContent(String.valueOf(toolMsg.getContent()) + marker);
        }
    }

    /**
     * Detect the agent's configured language.
     */
    private static String detectLanguage(DeepAgent deepAgent) {
        if (deepAgent == null) {
            return "cn";
        }
        if (deepAgent.getWorkspace() != null) {
            String lang = deepAgent.getWorkspace().getLanguage();
            if ("en".equalsIgnoreCase(lang)) {
                return "en";
            }
        }
        return "cn";
    }

    /**
     * Strip the prefix metadata from the ExitPlanModeTool result.
     *
     * <p>The result format is:
     * <pre>
     * 规划模式已结束。
     * 计划文件：xxx
     *
     * ## 计划：
     * &lt;plan_body&gt;
     * </pre>
     *
     * <p>We only keep the part after the {@code ## 计划：} / {@code ## Plan:} marker.
     */
    public static String extractPlanBody(String resultText) {
        for (String marker : new String[]{"## 计划：\n", "## Plan:\n"}) {
            if (resultText.contains(marker)) {
                return resultText.split(marker, 2)[1].strip();
            }
        }
        // Fallback: try to strip common prefixes
        String[] lines = resultText.strip().split("\n", 11);
        if (lines.length > 5) {
            return String.join("\n", java.util.Arrays.copyOfRange(lines, 5, lines.length)).strip();
        }
        return resultText.strip();
    }
}
