/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

/**
 * Prompt templates and constants for the {@code /recap} and {@code /btw}
 * side-question flows.
 *
 * <p>Mirrors Python's {@code jiuwenswarm/server/runtime/agent_adapter/
 * recap_prompts.py}. All wording is reproduced byte-for-byte from the
 * Python source so the model output stays consistent across the Python
 * and Java agents.
 *
 * @since 0.2.5
 */
public final class RecapPrompts {

    /**
     * Number of recent messages shown alongside a {@code /recap} request
     * (matches the Python constant).
     */
    public static final int RECENT_MESSAGE_WINDOW = 30;

    private RecapPrompts() {
    }

    /**
     * Build the {@code /recap} prompt.
     *
     * @param memory      session memory (broader context); may be {@code null}
     * @param language    language preference ({@code zh} → Chinese,
     *                    anything else → English)
     * @param currentMode authoritative runtime mode; passed as the
     *                    authoritative source of truth for the active
     *                    mode statement
     * @return the prompt body
     */
    public static String buildRecapPrompt(String memory, String language, String currentMode) {
        String memoryBlock = (memory != null && !memory.isEmpty())
                ? "Session memory (broader context):\n" + memory + "\n\n"
                : "";
        String modeBlock = (currentMode != null && !currentMode.isEmpty())
                ? "Authoritative runtime state:\n"
                        + "- Current mode: " + currentMode + "\n"
                        + "This value may be newer than mode statements in the conversation. "
                        + "If the recap mentions the active mode, use this value and do not infer it from history.\n\n"
                : "";

        if (language != null && language.toLowerCase().startsWith("zh")) {
            return memoryBlock + modeBlock
                    + "用户正在请求当前会话的快速回顾。"
                    + "用恰好1-3个短句来回答。"
                    + "首先说明高层任务——他们正在构建或调试什么，不要涉及实现细节。"
                    + "接下来：具体的下一步操作。"
                    + "跳过状态报告和提交记录。";
        }
        return memoryBlock + modeBlock
                + "The user is requesting a quick recap of the current session. "
                + "Write exactly 1-3 short sentences. "
                + "Start by stating the high-level task — what they are building or debugging, not implementation details. "
                + "Next: the concrete next step. "
                + "Skip status reports and commit recaps.";
    }

    /**
     * Convenience overload that defaults to English.
     */
    public static String buildRecapPrompt(String memory) {
        return buildRecapPrompt(memory, "en", null);
    }

    /**
     * Build the {@code /btw} side-question prompt. Tells the model this
     * is a side question with no tool access, that the main agent is not
     * interrupted, and the response is a one-off.
     *
     * <p>The main agent's system prompt is delivered via {@code
     * SystemMessage} and is intentionally not embedded here.
     *
     * @param question the user's side question
     * @param language language preference ({@code zh} → Chinese,
     *                 anything else → English)
     * @return the prompt body
     */
    public static String buildBtwPrompt(String question, String language) {
        String systemReminder =
                "<system-reminder>\n"
                        + "This is a side question from the user. You must answer this question directly "
                        + "in a single response.\n"
                        + "\n"
                        + "IMPORTANT CONTEXT:\n"
                        + "- You are a separate, lightweight agent spawned to answer this one question\n"
                        + "- The main agent is NOT interrupted - it continues working independently\n"
                        + "- You share the conversation context but are a completely separate instance\n"
                        + "- Do NOT reference being interrupted or what you were 'previously doing'\n"
                        + "\n"
                        + "CRITICAL CONSTRAINTS:\n"
                        + "- You have NO tools available - you cannot read files, run commands, search, "
                        + "or take any actions\n"
                        + "- This is a one-off response - there will be no follow-up turns\n"
                        + "- You can ONLY provide information based on what you already know from the "
                        + "conversation context\n"
                        + "- NEVER say things like 'Let me try...', 'I'll now...', 'Let me check...', "
                        + "or promise to take any action\n"
                        + "- If you don't know the answer, say so - do not offer to look it up or "
                        + "investigate\n"
                        + "\n"
                        + "Simply answer the question with the information you have.\n"
                        + "</system-reminder>\n";
        if (language != null && language.toLowerCase().startsWith("zh")) {
            return systemReminder
                    + "请用中文回答这个侧问题。\n"
                    + "问题：" + question + "\n";
        }
        return systemReminder
                + "\nQuestion: " + question + "\n";
    }

    /**
     * Convenience overload that defaults to English.
     */
    public static String buildBtwPrompt(String question) {
        return buildBtwPrompt(question, "en");
    }
}
