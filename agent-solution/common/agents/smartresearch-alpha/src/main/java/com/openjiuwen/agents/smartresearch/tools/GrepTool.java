/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.FilesystemTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.List;
import java.util.Map;

/**
 * Grep tool - adapter for FilesystemTool.searchText.
 *
 * <p>
 * Minimal adapter layer that wraps the existing FilesystemTool implementation
 * from agent-core-java, following the principle of not reinventing the wheel.
 *
 * @since 0.2.0
 */
public final class GrepTool extends Tool {
    private final FilesystemTool fsTool;
    private final String rootPath;

    /**
     * 带路径包含守卫的构造器（安全防线）：rootPath 非空时 invoke 委托前
     * 解析路径并检查落在根内，越界返回 error。FilesystemTool（agent-core
     * 0.1.16）无包含检查——绝对路径与 .. 前缀均可逃出根。
     *
     * @param fsTool 底层 FilesystemTool（agent-core）
     * @param rootPath work 根路径（守卫基准）
     */
    public GrepTool(FilesystemTool fsTool, String rootPath) {
        super(ToolCard.builder()
                .id("grep")
                .name("grep")
                .description("Search for a pattern in files under the specified path.")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "path", Map.of(
                                        "type", "string",
                                        "description", "The path to search in"),
                                "pattern", Map.of(
                                        "type", "string",
                                        "description", "The pattern to search for")),
                        "required", List.of("path", "pattern")))
                .build());
        this.fsTool = fsTool;
        this.rootPath = rootPath;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String path = args.get("path") instanceof String s ? s : null;
        String pattern = args.get("pattern") instanceof String p ? p : null;

        if (path == null || path.isBlank()) {
            return Map.of("error", "path is required");
        }
        if (pattern == null || pattern.isBlank()) {
            // 必填检查全部在根守卫之前（与 WriteFileTool 同口径：双重非法输入先报缺参，
            // 免得模型修完缺参再挨一次越界拒绝、多烧一轮工具调用）
            return Map.of("error", "pattern is required");
        }
        if (rootPath != null) {
            java.util.Optional<String> safe = FileToolFactory.resolveWithinRoot(path, rootPath);
            if (safe.isEmpty()) {
                return Map.of("error", "path escapes workspace root: " + path);
            }
            path = safe.get();
        }

        ToolOutput output = fsTool.searchText(path, pattern);
        if (output.isSuccess()) {
            return Map.of("matches", output.getData());
        } else {
            return Map.of("error", output.getError());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }
}