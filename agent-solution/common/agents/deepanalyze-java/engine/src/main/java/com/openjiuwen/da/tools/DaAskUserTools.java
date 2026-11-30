/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * ask_user 工具卡——向用户提问并等待回答（范围确认/歧义消除/方向选择）。
 *
 * <p>执行路径：正常通路是 core {@code AskUserRail} 拦截本工具调用（发
 * {@code AskUserRequest} 中断挂起任务，用户回答经会话 continuation 回填，
 * rail 解析为答案并作为工具结果交还模型）——本类 invoke 不会被走到。
 * rail 缺席（未挂载）时的降级形态对齐原版：返回可区分错误＋
 * "自行判断推进"的回退提示，不阻塞任务。</p>
 *
 * @since 0.1.3
 */
public final class DaAskUserTools {
    private DaAskUserTools() {
    }

    /**
     * ask_user——提问工具卡（实际应答由中断 rail 承载）。
     */
    public static final class AskUserTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "ask_user";

        /** 预设选项上限（原版契约）。 */
        private static final int MAX_OPTIONS = 4;

        /**
         * 构造。
         */
        public AskUserTool() {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Ask the user one or more questions and wait for the answers. Use for "
                            + "scope confirmation, ambiguity resolution, or direction choice. The task "
                            + "pauses until the user replies; options (max 4 per question) let the user "
                            + "pick a preset answer.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "questions", Map.of("type", "array",
                                            "description", "Questions to ask (usually one)",
                                            "items", Map.of("type", "object",
                                                    "properties", Map.of(
                                                            "question", Map.of("type", "string",
                                                                    "description", "The question to ask the user"),
                                                            "header", Map.of("type", "string",
                                                                    "description", "Short label for the question "
                                                                            + "(optional)"),
                                                            "options", Map.of("type", "array",
                                                                    "description", "Preset choices (max "
                                                                            + MAX_OPTIONS + "), optional",
                                                                    "items", Map.of("type", "object",
                                                                            "properties", Map.of(
                                                                                    "label", Map.of("type", "string",
                                                                                            "description",
                                                                                            "Choice text")),
                                                                            "required", List.of("label")))),
                                                    "required", List.of("question")))),
                            "required", List.of("questions")))
                    .build());
        }

        /**
         * 降级路径（rail 缺席时才可达）：可区分错误＋回退提示。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=answer:null/error/fallback）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return ToolOutput.builder().success(false)
                    .error("ask_user not available in this context (no user connection); "
                            + "proceed with best judgment")
                    .build();
        }

        @Override
        public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }
}
