/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.code.prompt;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Plan approval definitions — templates and helpers.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.code.prompt.plan_approval}.
 *
 * <p>Plan approval is text-only: {@code exit_plan_mode} tool_result shows the plan
 * plus a short marker; the next user message is interpreted by the server
 * as approve or feedback.
 */
public final class PlanApproval {

    private PlanApproval() {
    }

    public static final String PLAN_APPROVAL_EVENT_TYPE = "plan.approval_required";
    public static final String PLAN_MODE_EXITED_EVENT_TYPE = "plan.mode_exited";

    public static final String APPROVE_CMD_PREFIX = "plan.approve";
    public static final String REJECT_CMD_PREFIX = "plan.reject";

    public static final String PLAN_USER_APPROVED_FLAG = "_plan_user_approved";
    public static final String PLAN_SKIP_PAYLOAD_KEY = "plan_skip";
    public static final Set<String> PLAN_SKIP_OPTION_VALUES = Collections.singleton("plan_skip");
    public static final String PLAN_EXECUTE_PAYLOAD_KEY = "plan_execute";
    public static final Set<String> PLAN_EXECUTE_OPTION_VALUES = Collections.singleton("plan_execute");
    public static final String PLAN_EXECUTE_CTX_KEY = "_plan_execute_deferred";
    public static final String PLAN_REVISE_PAYLOAD_KEY = "plan_revise";
    public static final Set<String> PLAN_REVISE_OPTION_VALUES = Collections.singleton("plan_revise");
    public static final String PLAN_REMINDER_ORIGINAL_QUERY_KEY = "_plan_reminder_original_query";

    public static final Map<String, String> PLAN_SKIP_FEEDBACK = Map.of(
            "cn", "用户选择跳过本次计划审批，暂不执行，也未提出修改意见。",
            "en", "The user skipped this plan approval: do not implement yet, and no revision notes were given."
    );

    public static final Map<String, String> PLAN_SKIP_TURN_OUTPUT = Map.of(
            "cn", "已跳过本次计划审批。计划已保存，当前仍处于计划模式，可以继续补充意见。",
            "en", "Plan approval skipped. The plan is saved and you are still in plan mode; send revision notes whenever you are ready."
    );

    public static final Map<String, String> PENDING_APPROVAL_MARKER = Map.of(
            "cn", "\n\n---\n**仍在规划模式**，等待你确认计划。直接在输入框回复：\n- 同意开始执行：回复「好」「可以」「按计划实现」等（批准后将退出规划模式）\n- 需要修改：直接说明修改意见",
            "en", "\n\n---\n**Still in plan mode** — reply in chat to review this plan:\n- To approve and start implementation: \"ok\", \"approve\", \"implement the plan\", etc.\n- To revise: describe what to change"
    );

    public static final Map<String, String> APPROVED_NOTIFICATION = Map.of(
            "cn", "\n\n<system-reminder>\n用户已批准你的计划。立即开始执行。\n你现在处于 normal 模式，可以编辑文件、运行命令、进行修改。\n## 已批准的计划：\n{plan_content}\n</system-reminder>",
            "en", "\n\n<system-reminder>\nUser has approved your plan. Proceed with implementation.\nYou are now in normal mode. You can edit files, run commands, and make changes.\n## Approved Plan:\n{plan_content}\n</system-reminder>"
    );

    public static final Map<String, String> FEEDBACK_INJECTION = Map.of(
            "cn", "\n\n<system-reminder>\n用户要求修订计划（尚未批准执行）。请只修改计划文件，不要实现产品代码。\n你仍处于 plan 模式：禁止编辑计划文件以外的任何文件，禁止运行写操作。\n**修订完成后，再次调用 exit_plan_mode 提交审批。**\n\n**用户修订意见：**\n{user_message}\n</system-reminder>",
            "en", "\n\n<system-reminder>\nThe user wants plan revisions (implementation is NOT approved yet).\nYou are still in plan mode — edit ONLY the plan file. Do NOT implement product code.\nOnce revised, call exit_plan_mode again to submit for approval.\n\n**User revision request:**\n{user_message}\n</system-reminder>"
    );

    public enum PlanUserIntent {
        APPROVE,
        REVISE
    }

    private static final Set<String> APPROVAL_KEYWORDS_CN = Set.of(
            "好", "可以", "批准", "同意", "行", "没问题", "通过",
            "嗯", "好的", "可以了", "就这样", "ok", "okay", "approve"
    );
    private static final Set<String> APPROVAL_KEYWORDS_EN = Set.of(
            "ok", "okay", "approve", "yes", "yeah", "yep", "good",
            "looks good", "approved", "go ahead", "proceed"
    );
    private static final List<String> REJECT_PREFIXES_CN = Arrays.asList(
            "不行", "不好", "不要", "别", "不对", "不可以", "不同意");
    private static final List<String> REJECT_PREFIXES_EN = Arrays.asList(
            "reject", "no,", "no ", "don't", "do not");
    private static final List<String> REVISION_SUBSTRINGS = Arrays.asList(
            "修改", "改一下", "改成", "要改", "调整", "补充", "添加", "增加", "删除", "换成",
            "重新", "细化", "重写", "不够", "缺少", "有问题", "不满意", "换一个",
            "revise", "change", "modify", "update the plan", "add more", "remove",
            "instead", "rather than", "should also", "missing", "redo");

    private static final List<Pattern> IMPLEMENT_PATTERNS = Arrays.asList(
            Pattern.compile("按.{0,6}计划.{0,4}(实现|执行|做)"),
            Pattern.compile("按.{0,6}方案.{0,4}(实现|执行|做)"),
            Pattern.compile("开始(实现|执行|写代码|干活|做)"),
            Pattern.compile("(可以|去|动手|直接)(实现|执行|做|开工)"),
            Pattern.compile("^(实现|执行|开工)吧?[。.!]?$"),
            Pattern.compile("就这样(做|执行|实现)"),
            Pattern.compile("implement(\\s+the)?\\s+plan", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(start|go ahead|proceed)\\s+(with\\s+)?(implement|implementation|execution|building)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^implement(\\s+it)?[.!?]?$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^(execute|build|ship)(\\s+it|\\s+the\\s+plan)?[.!?]?$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("let'?s\\s+(implement|build|execute)", Pattern.CASE_INSENSITIVE)
    );

    public static String planSkipFeedback(String language) {
        String lang = language != null ? language.strip().toLowerCase() : "";
        return PLAN_SKIP_FEEDBACK.get(lang.startsWith("en") ? "en" : "cn");
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, String>> buildPlanApprovalActions(String language) {
        String lang = language != null ? language.strip().toLowerCase() : "cn";
        if (!lang.equals("en") && !lang.equals("cn")) lang = "cn";
        Map<String, String> labels = Map.of(
                "cn", "", "en", "");
        Map<String, Map<String, String>> labelMap = Map.of(
                "cn", Map.of("execute", "执行", "skip", "跳过", "revise", "下一步"),
                "en", Map.of("execute", "Execute", "skip", "Skip", "revise", "Next"));
        Map<String, String> langLabels = labelMap.getOrDefault(lang, labelMap.get("cn"));

        List<Map<String, String>> result = new ArrayList<>();
        String[][] actions = {
                {"execute", PLAN_EXECUTE_PAYLOAD_KEY, "no"},
                {"skip", PLAN_SKIP_PAYLOAD_KEY, "empty"},
                {"revise", PLAN_REVISE_PAYLOAD_KEY, "yes"}
        };
        for (String[] action : actions) {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("kind", action[0]);
            entry.put("value", action[1]);
            entry.put("requires_input", action[2]);
            entry.put("label", langLabels.get(action[0]));
            result.add(entry);
        }
        return result;
    }

    public static String wrapPlanRevisionFeedback(String userMessage, String language) {
        String lang = language != null && language.strip().toLowerCase().startsWith("en") ? "en" : "cn";
        return FEEDBACK_INJECTION.get(lang).replace("{user_message}", userMessage != null ? userMessage : "");
    }

    public static PlanUserIntent classifyPlanUserIntent(String userMessage) {
        String text = userMessage != null ? userMessage.strip() : "";
        if (text.isEmpty()) return PlanUserIntent.REVISE;

        if (text.startsWith(APPROVE_CMD_PREFIX)) return PlanUserIntent.APPROVE;
        if (text.startsWith(REJECT_CMD_PREFIX)) return PlanUserIntent.REVISE;

        String lower = text.toLowerCase();

        for (String prefix : REJECT_PREFIXES_CN) {
            if (text.startsWith(prefix)) return PlanUserIntent.REVISE;
        }
        for (String prefix : REJECT_PREFIXES_EN) {
            if (lower.startsWith(prefix)) return PlanUserIntent.REVISE;
        }

        if (hasRevisionIntent(text, lower)) return PlanUserIntent.REVISE;
        if (hasImplementationIntent(text)) return PlanUserIntent.APPROVE;
        if (isPureApproval(lower)) return PlanUserIntent.APPROVE;

        return PlanUserIntent.REVISE;
    }

    public static boolean isUserApproving(String userMessage) {
        return classifyPlanUserIntent(userMessage) == PlanUserIntent.APPROVE;
    }

    public static boolean isDirectPlanImplementRequest(String userMessage) {
        String text = userMessage != null ? userMessage.strip() : "";
        if (text.isEmpty()) return false;
        if (text.startsWith(APPROVE_CMD_PREFIX)) return true;
        if (classifyPlanUserIntent(text) != PlanUserIntent.APPROVE) return false;
        return hasImplementationIntent(text);
    }

    private static boolean hasRevisionIntent(String text, String lower) {
        for (String kw : REVISION_SUBSTRINGS) {
            if (text.contains(kw) || lower.contains(kw)) return true;
        }
        return false;
    }

    private static boolean hasImplementationIntent(String text) {
        for (Pattern pattern : IMPLEMENT_PATTERNS) {
            if (pattern.matcher(text).find()) return true;
        }
        return false;
    }

    private static boolean isPureApproval(String lower) {
        Set<String> allKeywords = new java.util.HashSet<>(APPROVAL_KEYWORDS_CN);
        allKeywords.addAll(APPROVAL_KEYWORDS_EN);
        for (String kw : allKeywords) {
            if (lower.equals(kw) || lower.startsWith(kw + " ") || lower.startsWith(kw + "。")) {
                return true;
            }
        }
        if (lower.length() <= 12) {
            for (String prefix : new String[]{"好", "可以", "行", "ok", "yes", "approve", "go", "yep", "proceed"}) {
                if (lower.startsWith(prefix)) return true;
            }
        }
        return false;
    }

    public static String extractFeedbackFromReject(String userMessage) {
        String text = userMessage != null ? userMessage.strip() : "";
        if (text.startsWith(REJECT_CMD_PREFIX)) {
            String rest = text.substring(REJECT_CMD_PREFIX.length()).strip();
            return !rest.isEmpty() ? rest : text;
        }
        return text;
    }
}
