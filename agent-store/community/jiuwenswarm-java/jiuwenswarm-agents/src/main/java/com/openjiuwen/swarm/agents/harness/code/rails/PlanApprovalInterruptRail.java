/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.rails;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.interrupt.ConfirmInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.swarm.agents.harness.code.prompt.PlanApproval;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Interrupt {@code exit_plan_mode} to show the plan for user approval.
 *
 * <p>Extends {@link ConfirmInterruptRail} with a plan-aware interrupt message
 * that reads the plan file and presents it inline. Mode restoration happens
 * inside {@code ExitPlanModeTool.invoke()} when the user approves.
 *
 * <p>Priority 78 — runs BEFORE the generic {@code CodeConfirmInterruptRail} (80)
 * but AFTER {@code AgentModeRail} (85) so plan mode enforcement is active.
 *
 * <p>Translation of {@code PlanApprovalInterruptRail} from
 * {@code jiuwenswarm/agents/harness/code/rails/code_plan_approval_interrupt_rail.py}.
 */
public class PlanApprovalInterruptRail extends ConfirmInterruptRail {

    private static final Logger LOGGER = Logger.getLogger(PlanApprovalInterruptRail.class.getName());

    private static final int MAX_PLAN_PREVIEW_CHARS = 3000;

    // ── Plan approval interrupt message templates ──

    private static final String PLAN_APPROVAL_TITLE_CN = "**计划审批**";
    private static final String PLAN_APPROVAL_TITLE_EN = "**Plan Approval**";
    private static final String PLAN_APPROVAL_INTRO_CN = "Agent 已完成计划制定，等待你审批：";
    private static final String PLAN_APPROVAL_INTRO_EN =
            "The agent has completed a plan and is requesting your approval:";
    private static final String PLAN_EMPTY_INTRO_CN = "Agent 请求退出 plan 模式，但计划文件为空。";
    private static final String PLAN_EMPTY_INTRO_EN =
            "The agent is requesting to exit plan mode, but the plan file is empty.";

    private static final String PLAN_APPROVAL_MESSAGE_CN_TEMPLATE =
            "**计划审批**\n\n" + PLAN_APPROVAL_INTRO_CN + "\n\n{plan_preview}\n\n"
                    + "---\n请选择：\n- **批准**：退出 plan 模式，开始执行计划\n"
                    + "- **拒绝**：留在 plan 模式，Agent 将根据你的反馈修改计划";

    private static final String PLAN_APPROVAL_MESSAGE_EN_TEMPLATE =
            "**Plan Approval**\n\n" + PLAN_APPROVAL_INTRO_EN + "\n\n{plan_preview}\n\n"
                    + "---\nChoose:\n- **Approve**: Exit plan mode and begin implementation\n"
                    + "- **Reject**: Stay in plan mode, the agent will revise the plan based on your feedback";

    private static final String PLAN_EMPTY_MESSAGE_CN_TEMPLATE =
            "**计划审批**\n\n" + PLAN_EMPTY_INTRO_CN + "\n\n"
                    + "---\n请选择：\n- **批准**：退出 plan 模式（无计划内容）\n"
                    + "- **拒绝**：留在 plan 模式，让 Agent 先写好计划";

    private static final String PLAN_EMPTY_MESSAGE_EN_TEMPLATE =
            "**Plan Approval**\n\n" + PLAN_EMPTY_INTRO_EN + "\n\n"
                    + "---\nChoose:\n- **Approve**: Exit plan mode (no plan content)\n"
                    + "- **Reject**: Stay in plan mode, let the agent write a plan first";

    private static final String[] PLAN_CHOICE_MARKERS = {"\n---\n请选择：", "\n---\nChoose:"};

    private DeepAgent agent;

    /**
     * Create a plan-approval interrupt rail for {@code exit_plan_mode}.
     */
    public PlanApprovalInterruptRail() {
        super(List.of("exit_plan_mode"));
        setPriority(78);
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

    /**
     * Override to inject plan content into the interrupt message.
     *
     * <p>On first call (userInput is null): reads the plan file and builds a rich
     * approval message showing the plan content.
     *
     * <p>On resume: delegates to {@link ConfirmInterruptRail#resolveInterrupt} which
     * handles {@code ConfirmPayload} deserialization and approve/reject.
     */
    @Override
    public InterruptDecision resolveInterrupt(
            com.openjiuwen.harness.rails.CallbackContext ctx, Object toolCall, Object userInput,
            Map<String, Object> autoConfirmConfig) {
        // First call — show plan content in the interrupt message
        if (userInput == null && toolCall != null) {
            String planContent = readPlanContent(null);
            String language = detectLanguage();
            String message = buildApprovalMessage(planContent, language);
            InterruptRequest request = new InterruptRequest(message, buildPayloadSchema(), "exit_plan_mode");
            return new InterruptResult(request);
        }

        // Determine plan_skip / plan_execute / plan_revise from user input
        boolean planSkip = userInput instanceof Map<?, ?> map && map.containsKey(PlanApproval.PLAN_SKIP_PAYLOAD_KEY);
        boolean planExecute = userInput instanceof Map<?, ?> map2
                && map2.containsKey(PlanApproval.PLAN_EXECUTE_PAYLOAD_KEY);
        boolean planRevise = userInput instanceof Map<?, ?> map3
                && map3.containsKey(PlanApproval.PLAN_REVISE_PAYLOAD_KEY);

        // Wrap Web "revise" feedback so the model sees it was not approved
        if (planRevise && userInput instanceof Map<?, ?> reviseMap) {
            String feedback = stringValue(reviseMap.get("feedback"));
            Map<String, Object> wrappedInput = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : reviseMap.entrySet()) {
                wrappedInput.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            wrappedInput.put("feedback", PlanApproval.wrapPlanRevisionFeedback(feedback, detectLanguage()));
            userInput = wrappedInput;
        }

        // Resume — delegate to parent (handles approve/reject)
        InterruptDecision decision = super.resolveInterrupt(ctx, toolCall, userInput, autoConfirmConfig);

        // Mark plan_execute only after decision (parent may reject on validation failure)
        if (planExecute && !(decision instanceof RejectResult)) {
            putExtra(ctx, PlanApproval.PLAN_EXECUTE_CTX_KEY, true);
        }

        // When the user rejects, set persistent markers for CodeAgentModeRail
        if (decision instanceof RejectResult) {
            putExtra(ctx, "_plan_rejected", true);
            if (planSkip) {
                putExtra(ctx, "_plan_skipped", true);
                String skipOutput = PlanApproval.PLAN_SKIP_TURN_OUTPUT.get(detectLanguage());
                if (skipOutput == null) {
                    skipOutput = PlanApproval.PLAN_SKIP_TURN_OUTPUT.get("cn");
                }
                requestForceFinish(ctx, skipOutput);
                LOGGER.info("[PlanApprovalInterruptRail] Plan approval skipped; "
                        + "staying in plan mode and finishing this turn");
            }
        }
        return decision;
    }

    /**
     * Detect the agent's configured language.
     */
    private String detectLanguage() {
        if (agent != null && agent.getWorkspace() != null) {
            String lang = agent.getWorkspace().getLanguage();
            if ("en".equalsIgnoreCase(lang)) {
                return "en";
            }
        }
        return "cn";
    }

    /**
     * Read the plan file content for display in the approval dialog.
     */
    private String readPlanContent(com.openjiuwen.harness.rails.CallbackContext ctx) {
        if (agent == null) {
            return "";
        }
        Path planPath = agent.getPlanFilePath();
        if (planPath == null || !Files.isRegularFile(planPath)) {
            return "";
        }
        try {
            return Files.readString(planPath).strip();
        } catch (Exception exc) {
            LOGGER.warning("[PlanApprovalInterruptRail] Failed to read plan file "
                    + planPath + ": " + exc.getMessage());
            return "";
        }
    }

    /**
     * Build the interrupt message with plan preview.
     */
    private String buildApprovalMessage(String planContent, String language) {
        String template;
        if ("en".equals(language)) {
            template = planContent != null && !planContent.isEmpty()
                    ? PLAN_APPROVAL_MESSAGE_EN_TEMPLATE
                    : PLAN_EMPTY_MESSAGE_EN_TEMPLATE;
        } else {
            template = planContent != null && !planContent.isEmpty()
                    ? PLAN_APPROVAL_MESSAGE_CN_TEMPLATE
                    : PLAN_EMPTY_MESSAGE_CN_TEMPLATE;
        }
        String preview = planContent != null ? planContent : "";
        if (preview.length() > MAX_PLAN_PREVIEW_CHARS) {
            preview = preview.substring(0, MAX_PLAN_PREVIEW_CHARS) + "\n\n… (truncated)";
        }
        return template.replace("{plan_preview}", preview);
    }

    /**
     * Build the payload schema for the plan-approval interrupt.
     */
    private Map<String, Object> buildPayloadSchema() {
        return new HashMap<>();
    }

    private static String stringValue(Object value) {
        return value != null ? String.valueOf(value) : "";
    }

    // ── Static message helpers ──

    /**
     * Return whether {@code message} is a plan-approval interrupt copy.
     */
    public static boolean isPlanApprovalMessage(String message) {
        if (message == null) {
            return false;
        }
        String normalized = message.strip();
        return normalized.contains(PLAN_APPROVAL_TITLE_CN) || normalized.contains(PLAN_APPROVAL_TITLE_EN);
    }

    /**
     * Remove the text-only approve/reject list from a plan-approval message.
     */
    public static String stripInlinePlanApprovalChoices(String message) {
        if (message == null) {
            return "";
        }
        for (String marker : PLAN_CHOICE_MARKERS) {
            if (message.contains(marker)) {
                return message.split(marker, 2)[0].strip();
            }
        }
        return message;
    }

    /**
     * Extract {@code (plan_content, language)} from a plan-approval message.
     */
    public static String[] extractPlanApprovalContent(String message) {
        String stripped = stripInlinePlanApprovalChoices(message).strip();
        if (stripped.startsWith(PLAN_APPROVAL_TITLE_EN)) {
            String body = stripped.substring(PLAN_APPROVAL_TITLE_EN.length()).strip();
            if (body.startsWith(PLAN_EMPTY_INTRO_EN)) {
                return new String[]{"", "en"};
            }
            if (body.startsWith(PLAN_APPROVAL_INTRO_EN)) {
                body = body.substring(PLAN_APPROVAL_INTRO_EN.length()).strip();
            }
            return new String[]{body.strip(), "en"};
        }
        if (stripped.startsWith(PLAN_APPROVAL_TITLE_CN)) {
            String body = stripped.substring(PLAN_APPROVAL_TITLE_CN.length()).strip();
            if (body.startsWith(PLAN_EMPTY_INTRO_CN)) {
                return new String[]{"", "cn"};
            }
            if (body.startsWith(PLAN_APPROVAL_INTRO_CN)) {
                body = body.substring(PLAN_APPROVAL_INTRO_CN.length()).strip();
            }
            return new String[]{body.strip(), "cn"};
        }
        return new String[]{stripped, "cn"};
    }

    /**
     * Build structured approve/reject options from a plan-approval message.
     */
    public static List<Map<String, String>> buildPlanApprovalOptionsFromMessage(String message) {
        String stripped = stripInlinePlanApprovalChoices(message).strip();
        String[] contentLang = extractPlanApprovalContent(message);
        String language = contentLang[1];

        if ("en".equals(language)) {
            if (stripped.contains(PLAN_EMPTY_INTRO_EN)) {
                return List.of(
                        option("Approve", "approve", "Exit plan mode (no plan content)"),
                        option("Reject", "reject", "Stay in plan mode, let the agent write a plan first"));
            }
            return List.of(
                    option("Approve", "approve", "Exit plan mode and begin implementation"),
                    option("Reject", "reject", "Stay in plan mode, the agent will revise the plan based on your feedback"));
        }
        if (stripped.contains(PLAN_EMPTY_INTRO_CN)) {
            return List.of(
                    option("批准", "approve", "退出 plan 模式（无计划内容）"),
                    option("拒绝", "reject", "留在 plan 模式，让 Agent 先写好计划"));
        }
        return List.of(
                option("批准", "approve", "退出 plan 模式，开始执行计划"),
                option("拒绝", "reject", "留在 plan 模式，Agent 将根据你的反馈修改计划"));
    }

    private static Map<String, String> option(String label, String value, String description) {
        Map<String, String> opt = new LinkedHashMap<>();
        opt.put("label", label);
        opt.put("value", value);
        opt.put("description", description);
        return opt;
    }

    private static void putExtra(com.openjiuwen.harness.rails.CallbackContext ctx, String key, Object value) {
        if (ctx != null) {
            ctx.put(key, value);
        }
    }

    private static void requestForceFinish(com.openjiuwen.harness.rails.CallbackContext ctx, String skipOutput) {
        if (ctx == null) {
            return;
        }
        ctx.put("force_finish", Boolean.TRUE);
        ctx.put("force_finish_result", Map.of("output", skipOutput, "result_type", "answer"));
    }
}
