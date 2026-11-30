/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.da.toolcontext.DaToolContextRail;
import com.openjiuwen.da.tools.env.PushContentRequest;
import com.openjiuwen.da.tools.env.PushFileRequest;
import com.openjiuwen.da.tools.env.PushResult;
import com.openjiuwen.da.tools.env.PushedHistory;
import com.openjiuwen.da.tools.env.PushReference;
import com.openjiuwen.da.tools.env.SessionOutputChannel;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 会话推送工具族——把内容/文件交付到用户侧输出通道（契约逐字段对齐 TS 原版）。
 *
 * <p>工具返回 ToolOutput 信封（data＝推送三态结果 Map）；模型可见面经
 * {@link DaToolResultJsonRail} 统一 JSON 序列化（AFTER_TOOL_CALL 优先级
 * 110 &gt; ToolTrackingRail 100）。三个工具不挂载到子 Agent 与工作流成员
 * （推送只由主 Agent 发起，装配面天然满足——工作流成员不装本族）。
 * data 的 2000 字符是描述内引导值（对齐 TS 契约文本），实施层硬上限是
 * 通道的 2M 截断＋质量告警。</p>
 *
 * @since 0.1.3
 */
public final class DaPushTools {
    private DaPushTools() {
    }

    /**
     * push_content——推送结构化内容卡片（data 短文 / filePath 长文两态）。
     *
     * @since 0.1.3
     */
    public static final class PushContentTool extends Tool {
        /**
         * 工具 id。
         */
        public static final String TOOL_ID = "push_content";

        private final SessionOutputChannel channel;

        /**
         * 构造工具。
         *
         * @param channel 会话输出通道
         */
        public PushContentTool(final SessionOutputChannel channel) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .parallelSafe(false)
                    .description("Push a structured content card to the user. Use filePath for long content "
                            + "(files written earlier in the session) and data for short text (< 2000 chars). "
                            + "filePath takes precedence and is read directly from the session workspace "
                            + "without passing through the model context. type: table/text/code/file/"
                            + "markdown/chart/image/audio/video. type=file asks the user to confirm first, "
                            + "the same as push_file.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "type", Map.of("type", "string",
                                            "enum", List.of("table", "text", "code", "file", "markdown",
                                                    "chart", "image", "audio", "video"),
                                            "description", "Content type of the card"),
                                    "title", Map.of("type", "string", "description", "Card title"),
                                    "data", Map.of("type", "string",
                                            "description", "Short content (< 2000 chars); mutually "
                                                    + "exclusive with filePath"),
                                    "filePath", Map.of("type", "string",
                                            "description", "Workspace-relative file to push (preferred "
                                                    + "for long content); takes precedence over data"),
                                    "format", Map.of("type", "string",
                                            "description", "Format hint (csv, json, python, sql, "
                                                    + "markdown, ...)"),
                                    "force", Map.of("type", "boolean",
                                            "description", "Push again even if the same content was "
                                                    + "already pushed in this session"),
                                    "references", Map.of("type", "array",
                                            "description", "Optional citation entries "
                                                    + "(docId/pageId/title/level/snippet/"
                                                    + "highlight) persisted for tracing")),
                            "required", List.of("type", "title")))
                    .build());
            this.channel = channel;
        }

        /**
         * 执行推送（参数校验→通道→JSON 结果）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data＝推送三态结果 Map）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String type = ToolArgs.str(args.get("type"));
            String title = ToolArgs.str(args.get("title"));
            if (type.isBlank() || title.isBlank()) {
                return ToolOutput.builder().success(false).error("type and title are required").build();
            }
            PushResult result = channel.pushContent(new PushContentRequest(type, title,
                    ToolArgs.str(args.get("data")), ToolArgs.str(args.get("filePath")),
                    ToolArgs.str(args.get("format")),
                    args.get("force") instanceof Boolean b && b,
                    parseReferences(args.get("references")),
                    ToolArgs.str(args.get(DaToolContextRail.RESERVED_SESSION_KEY)),
                    ToolArgs.str(args.get(DaToolContextRail.RESERVED_TENANT_KEY))));
            return ToolOutput.builder().success(result.error().isEmpty())
                    .data(result.fields())
                    .error(result.error().orElse(null))
                    .build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * push_file——推送任意文件（含二进制）到前端供下载/预览。
     *
     * @since 0.1.3
     */
    public static final class PushFileTool extends Tool {
        /**
         * 工具 id。
         */
        public static final String TOOL_ID = "push_file";

        private final SessionOutputChannel channel;

        /**
         * 构造工具。
         *
         * @param channel 会话输出通道
         */
        public PushFileTool(final SessionOutputChannel channel) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .parallelSafe(false)
                    .description("Push any file (including binary) to the user for download or preview. "
                            + "Multimedia files render inline; other types show as downloadable cards. "
                            + "Use push_content for inline text content (markdown, tables, code) instead.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "filePath", Map.of("type", "string",
                                            "description", "Workspace-relative file path to push "
                                                    + "(e.g. a path returned by write_file)"),
                                    "title", Map.of("type", "string",
                                            "description", "File title shown on the card"),
                                    "mimeType", Map.of("type", "string",
                                            "description", "Optional explicit MIME type; inferred "
                                                    + "from the file extension when omitted"),
                                    "force", Map.of("type", "boolean",
                                            "description", "Push again even if the same file content "
                                                    + "was already pushed in this session")),
                            "required", List.of("filePath", "title")))
                    .build());
            this.channel = channel;
        }

        /**
         * 执行推送（参数校验→通道→JSON 结果）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data＝推送三态结果 Map）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String filePath = ToolArgs.str(args.get("filePath"));
            String title = ToolArgs.str(args.get("title"));
            if (filePath.isBlank() || title.isBlank()) {
                return ToolOutput.builder().success(false).error("filePath and title are required").build();
            }
            PushResult result = channel.pushFile(new PushFileRequest(filePath, title,
                    ToolArgs.str(args.get("mimeType")),
                    args.get("force") instanceof Boolean b && b,
                    ToolArgs.str(args.get(DaToolContextRail.RESERVED_SESSION_KEY)),
                    ToolArgs.str(args.get(DaToolContextRail.RESERVED_TENANT_KEY))));
            return ToolOutput.builder().success(result.error().isEmpty())
                    .data(result.fields())
                    .error(result.error().orElse(null))
                    .build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * list_pushed_content——查询本会话已推送内容（推送前查重参考）。
     *
     * @since 0.1.3
     */
    public static final class ListPushedContentTool extends Tool {
        /**
         * 工具 id。
         */
        public static final String TOOL_ID = "list_pushed_content";

        /**
         * 返回条数上限（结果封顶；totalPushed 为真值总数）。
         */
        private static final int LIST_LIMIT = 50;

        private final SessionOutputChannel channel;

        /**
         * 构造工具。
         *
         * @param channel 会话输出通道
         */
        public ListPushedContentTool(final SessionOutputChannel channel) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("List what has already been pushed to the user in this session "
                            + "(history of push_file / push_content). Check before pushing to avoid "
                            + "duplicates. Each item carries title, pushedVia (push_content/"
                            + "push_file), timestamp and a content-hash prefix; file pushes also "
                            + "carry fileName, fileSize and mimeType.")
                    .inputParams(Map.of("type", "object", "properties", Map.of()))
                    .build());
            this.channel = channel;
        }

        /**
         * 查询推送历史（无会话上下文时按原版口径返回空列表与说明）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data＝结果 Map）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            if (DaSessionWorkspace.currentSessionId().isEmpty()) {
                return ToolOutput.builder().success(true)
                        .data(Map.of("items", List.of(),
                                "note", "No session context — pushed history is not available."))
                        .build();
            }
            PushedHistory history = channel.listPushed(LIST_LIMIT);
            return ToolOutput.builder().success(true).data(history.toMap()).build();
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * 组装通道工具（push_content + push_file + list_pushed_content）。
     *
     * @param channel 会话输出通道
     * @return 工具列表
     */
    public static List<Tool> all(final SessionOutputChannel channel) {
        return List.of(new PushContentTool(channel), new PushFileTool(channel),
                new ListPushedContentTool(channel));
    }

    private static List<PushReference> parseReferences(final Object raw) {
        if (!(raw instanceof List<?> entries)) {
            return List.of();
        }
        List<PushReference> refs = new java.util.ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> map)) {
                continue;
            }
            refs.add(new PushReference(ToolArgs.str(map.get("docId")),
                    ToolArgs.str(map.get("pageId")), ToolArgs.str(map.get("title")),
                    ToolArgs.str(map.get("level")), ToolArgs.str(map.get("snippet")),
                    ToolArgs.str(map.get("highlight"))));
        }
        return refs;
    }
}
