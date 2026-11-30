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
 * Read file tool - adapter for FilesystemTool.readFile.
 *
 * <p>
 * Minimal adapter layer that wraps the existing FilesystemTool implementation
 * from agent-core-java, following the principle of not reinventing the wheel.
 *
 * @since 0.2.0
 */
public final class ReadFileTool extends Tool {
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
    public ReadFileTool(FilesystemTool fsTool, String rootPath) {
        super(ToolCard.builder()
                .id("read_file")
                .name("read_file")
                .description("Read the content of a file at the specified path.")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "path", Map.of(
                                        "type", "string",
                                        "description", "The path of the file to read")),
                        "required", List.of("path")))
                .build());
        this.fsTool = fsTool;
        this.rootPath = rootPath;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String path = args.get("path") instanceof String s ? s : null;
        if (path == null || path.isBlank()) {
            return Map.of("error", "path is required");
        }
        if (rootPath != null) {
            java.util.Optional<String> safe = FileToolFactory.resolveWithinRoot(path, rootPath);
            if (safe.isEmpty()) {
                return Map.of("error", "path escapes workspace root: " + path);
            }
            path = safe.get();
        }

        ToolOutput output = fsTool.readFile(path);
        if (output.isSuccess()) {
            return Map.of("content", output.getData());
        } else {
            return Map.of("error", output.getError());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }
}