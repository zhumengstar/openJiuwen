/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.recommendation;

/**
 * Proactive recommendation LLM prompt templates.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.recommendation.proactive_prompts}.
 *
 * <p>Proactive action phrasing is kept separate from logic code so prompt edits
 * don't touch the engine.
 */
public final class ProactivePrompts {

    private ProactivePrompts() {
    }

    /**
     * Decision prompt: based on the current conversation, decide whether to recommend.
     *
     * <p>Use {@link String#format(String, Object...)} with one argument:
     * the conversation summary.
     */
    public static final String UNIFIED_ANALYSIS_PROMPT =
            "你是用户洞察与推荐助手。以下是用户的综合情境信息（含当前对话、历史推荐、日程与候选 skill）。\n\n"
                    + "%s\n\n"
                    + "请基于以上信息，决定是否需要主动与用户发起推荐。输出 JSON。\n\n"
                    + "⚠️ 重要：只从「当前对话」的 `[User]:` 消息中理解用户意图。\n"
                    + "- `[Assistant]:` 是系统回复（含推荐话术、skill 介绍），不是用户意图\n"
                    + "- 「候选 Skill」是系统安装的工具清单，不是用户兴趣\n"
                    + "- 「历史推荐记录」是系统推过的内容，不是用户意图，尽量避免重复推荐\n\n"
                    + "推荐类型（优先级从高到低）：\n\n"
                    + "a. \"task_reminder\"：用户在当前对话中明确表达未完成的事。\n"
                    + "   另：若「即将到来的日程」中有近期事件（如会议、约会），可提醒，target 为事件标题。\n\n"
                    + "b. \"skill_recommend\"：基于当前对话 + 日程，判断有已安装的候选 Skill 能帮用户应对场景。\n"
                    + "   - 综合分析当前对话内容 + 日程事件 + 候选 Skill 列表\n"
                    + "   - reason 必须引用当前对话的 [User]: 或日程事件\n\n"
                    + "c. \"need_exploration\"：基于当前对话中用户明确表达的兴趣，推理潜在方向。\n"
                    + "   target 是探索方向（非 skill 名），禁止凭空联想。\n\n"
                    + "⚠️ 约束：\n"
                    + "- decision.type 为 \"skill_recommend\" 时，target 必须是「候选 Skill」列表里实际存在的 skill 名称。\n"
                    + "- reason 必须逐字引用依据来源（[User]: 原话用「」括起；日程事件用事件标题），禁止概括改写。\n"
                    + "  主 agent 据此生成话术、不再回翻自己上下文窗口——若 reason 是概括而非原话，主 agent\n"
                    + "  在自己窗口里找不到对应字面内容时会误判为凭空推荐并当场否定，产出自相矛盾的话术。\n"
                    + "- 如当前无合适推荐，decision 返回 null。\n\n"
                    + "输出 JSON 格式：\n"
                    + "{\n"
                    + "  \"decision\": {\n"
                    + "    \"type\": \"skill_recommend|task_reminder|need_exploration\",\n"
                    + "    \"target\": \"skill名称/待办事项/探索方向\",\n"
                    + "    \"reason\": \"推荐原因（引用 [User]: 对话内容或日程事件）\",\n"
                    + "    \"urgency\": 0.0-1.0\n"
                    + "  } | null\n"
                    + "}";

    /**
     * Directive prompt: package the decision as a message for the main agent to generate phrasing.
     *
     * <p>Use {@link String#format(String, Object...)} with three arguments:
     * rec_type, target, reason (and target is used twice).
     */
    public static final String DIRECTIVE_PROMPT =
            "[主动推荐指令]\n"
                    + "推荐类型：%s\n"
                    + "推荐内容：%s\n"
                    + "推荐依据：%s\n\n"
                    + "请基于以上信息，以助手身份自然地向用户发起这条推荐。要求：\n"
                    + "- 2-3句话，口语化，不像广告\n"
                    + "- 不要直接说\"这是系统推荐\"，自然融入对话\n"
                    + "- ⚠️ 「推荐依据」是本次推荐的素材来源，直接据此生成话术，不必回翻自己的上下文窗口核实。\n"
                    + "- ⚠️ 话术必须自然地包含「推荐内容」的字面内容，这是硬约束：\n"
                    + "  · skill_recommend：必须出现「%s」这个 skill 名（用户后续说\"装上/用用看\"时，\n"
                    + "    助手要能从对话历史里知道推荐的是哪个 skill——directive 指令本身不进历史，\n"
                    + "    skill 名只能靠这条话术带进 context。自然地嵌入即可，不要生硬报名字）。\n"
                    + "  · task_reminder：必须出现「%s」这个待办/事件名。\n"
                    + "  · need_exploration：必须出现「%s」这个探索方向。\n"
                    + "- 给出行动引导（如\"要不要现在试试\" / \"需要我帮你开始吗\"）\n"
                    + "- 语气按推荐类型调整：\n"
                    + "  · task_reminder：关切提醒，像贴心的助手\n"
                    + "  · skill_recommend：从用户痛点切入，自然引出工具；落到行动上倾向于\"用它把这件事办了\"，\n"
                    + "    让用户感受到是直接上手解决问题，而不是先走一道准备/配置\n"
                    + "  · need_exploration：像同事间的建议，让用户觉得这个方向有意思\n"
                    + "输出纯文本话术，不要 JSON，不要标题。\n";
}
