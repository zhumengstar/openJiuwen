/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import java.util.regex.Pattern;

/**
 * A2UI prompt instruction builders.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/prompt_instructions.py}.
 * The Java port translates the 4 public functions with real
 * bodies: the browser-workflow intent detector, the
 * browser-workflow instruction template, the autonomy
 * instruction template (zh / en), and the
 * generation-disabled instruction template (zh / en).</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Browser-workflow intent detector: real regex + marker
 *       check (matches Python's _BROWSER_WORKFLOW_INTENT_RE
 *       + _BROWSER_WORKFLOW_ACTION_MARKERS).</li>
 *   <li>Browser-workflow instruction: real English template
 *       (matches Python's build_a2ui_browser_workflow_instruction).</li>
 *   <li>Autonomy instruction: real zh / en template (matches
 *       Python's build_a2ui_autonomy_instruction).</li>
 *   <li>Generation-disabled instruction: real zh / en template
 *       (matches Python's
 *       build_a2ui_generation_disabled_instruction).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiPromptInstructions {

    private A2uiPromptInstructions() {
    }

    /** Browser-action markers that flag a request as browser-related. */
    private static final String[] BROWSER_WORKFLOW_ACTION_MARKERS = {
            "browser_preflight_submit", "browser_task", "browser",
            "visit_url", "navigate", "click", "fill_form"
    };

    /**
     * Regex that matches a (verb + object) or (object + verb) pair
     * in either English or Chinese where the verb is a browser
     * action and the object is a browser target (or vice versa).
     * Mirrors Python's
     * {@code _BROWSER_WORKFLOW_INTENT_RE}.
     */
    private static final Pattern BROWSER_WORKFLOW_INTENT_RE = Pattern.compile(
            "(?:book|reserve|buy|purchase|checkout|fill|submit|search|summari[sz]e|"
                    + "reply|clean|archive|delete|post|publish|comment|like|follow|open|click)"
                    + ".{0,80}"
                    + "(?:browser|web(?:site)?|gmail|e-?mail|mailbox|hotel|ticket|form|"
                    + "social(?:\\s+media)?|facebook|instagram|linkedin|x\\.com|twitter)"
                    + "|"
                    + "(?:browser|web(?:site)?|gmail|e-?mail|mailbox|hotel|ticket|form|"
                    + "social(?:\\s+media)?|facebook|instagram|linkedin|x\\.com|twitter)"
                    + ".{0,80}"
                    + "(?:book|reserve|buy|purchase|checkout|fill|submit|search|summari[sz]e|"
                    + "reply|clean|archive|delete|post|publish|comment|like|follow|open|click)"
                    + "|"
                    + "(?:预订|预约|购买|下单|填写|提交|搜索|查找|总结|回复|清理|归档|删除|"
                    + "发布|发帖|评论|点赞|关注|打开|点击)"
                    + ".{0,40}"
                    + "(?:浏览器|网页|网站|邮箱|邮件|收件箱|酒店|宾馆|机票|车票|表单|"
                    + "社交媒体|微博|小红书)"
                    + "|"
                    + "(?:浏览器|网页|网站|邮箱|邮件|收件箱|酒店|宾馆|机票|车票|表单|"
                    + "社交媒体|微博|小红书)"
                    + ".{0,40}"
                    + "(?:预订|预约|购买|下单|填写|提交|搜索|查找|总结|回复|清理|归档|删除|"
                    + "发布|发帖|评论|点赞|关注|打开|点击)"
                    + ")",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * Whether a value looks like a browser-workflow request. Mirrors
     * Python's {@code is_a2ui_browser_workflow_request}.
     */
    public static boolean isA2uiBrowserWorkflowRequest(Object value) {
        String text;
        if (value instanceof String s) {
            text = s;
        } else if (value instanceof java.util.Map<?, ?> || value instanceof java.util.List<?>) {
            try {
                text = com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter
                        .toJson(value);
            } catch (Exception ex) {
                text = String.valueOf(value);
            }
        } else {
            text = String.valueOf(value == null ? "" : value);
        }
        String normalized = text.toLowerCase();
        for (String marker : BROWSER_WORKFLOW_ACTION_MARKERS) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        return BROWSER_WORKFLOW_INTENT_RE.matcher(text).find();
    }

    /**
     * Build the browser-workflow instruction for inclusion in the
     * A2UI system prompt. Mirrors Python's
     * {@code build_a2ui_browser_workflow_instruction}.
     */
    public static String buildA2uiBrowserWorkflowInstruction() {
        String preflightEn =
                " Browser task preflight: when the user asks you to perform a browser "
                        + "automation task such as booking tickets, reserving hotels, buying "
                        + "products, filling forms, handling webmail, posting to social media, or "
                        + "comparing purchasable options, first check "
                        + "whether the task has enough user-confirmed details before calling any "
                        + "browser tool or browser subagent. If required details are missing and "
                        + "the Web A2UI channel is available, do not start browser automation yet. "
                        + "Instead, render an A2UI information-collection or confirmation form. "
                        + "Do not ask for those missing browser-task details through plain natural "
                        + "language, Markdown, or the ask_user tool when A2UI is available. "
                        + "The submit Button action name MUST be 'browser_preflight_submit'. Its "
                        + "name MUST be the URL of the form, its submit action name MUST be "
                        + "'submit_form', and the valueMap MUST carry the user-confirmed fields. "
                        + "If the user later confirms, the runtime routes the button click to a "
                        + "browser agent that fills the form and confirms the final order. "
                        + "Never buy, book, pay, submit an order, or perform any irreversible "
                        + "action without a final explicit user confirmation after the browser has "
                        + "shown the exact option or order summary.\n";
        return "## Browser workflows (only for browser-task requests)\n\n"
                + "When the user's question is a browser task (booking / purchase / form "
                + "submission / webmail / social post / comparison), the response may include "
                + "A2UI blocks that drive the runtime's browser agent. Follow these rules:\n"
                + preflightEn
                + " Selection rules: when the user has selected one option from a list or "
                + "form, treat the selection as authoritative and continue from the current "
                + "browser state; do not re-search, do not change city/date/guest filters, and "
                + "do not restart from scratch. If a final order summary or payment page is "
                + "visible, emit a confirmation block (Button action names "
                + "'confirm_payment' / 'cancel_payment') before clicking. Never buy, book, pay, "
                + "or submit an irreversible action without that final confirmation step.";
    }

    /**
     * Build the autonomy / initiative instruction. Mirrors Python's
     * {@code build_a2ui_autonomy_instruction}. Bilingual: returns
     * the Chinese version when {@code language} is "zh" or "cn",
     * English otherwise.
     */
    public static String buildA2uiAutonomyInstruction(String language) {
        boolean zh = language != null
                && (language.equals("zh") || language.equals("cn"));
        if (zh) {
            return "## 自主性\n\n"
                    + "当问题可以用 A2UI 0.8 schema 自然回答时，倾向于主动输出 A2UI（不要等用户明确要求）。"
                    + "当问题更适合纯文本时（如解释性、简短澄清、敏感内容），"
                    + "保持纯文本回答，避免无意义的 A2UI 表单。";
        }
        return "## Autonomy\n\n"
                + "When the question can be naturally answered with the A2UI 0.8 schema, "
                + "prefer to emit A2UI (do not wait for an explicit user request). When the "
                + "question is better answered as plain text (explanations, short clarifications, "
                + "sensitive content), keep the plain-text response and avoid emitting an A2UI "
                + "form that adds no value.";
    }

    /**
     * Build the generation-disabled instruction. Mirrors Python's
     * {@code build_a2ui_generation_disabled_instruction}. Bilingual.
     */
    public static String buildA2uiGenerationDisabledInstruction(String language) {
        boolean zh = language != null
                && (language.equals("zh") || language.equals("cn"));
        if (zh) {
            return "## A2UI 已关闭\n\n"
                    + "当前会话的 A2UI 输出已关闭，请使用纯文本、Markdown 或 ask_user 工具回答。";
        }
        return "## A2UI generation disabled\n\n"
                + "A2UI generation is disabled for this session; use plain text, Markdown, "
                + "or the ask_user tool instead of emitting an A2UI block.";
    }
}
