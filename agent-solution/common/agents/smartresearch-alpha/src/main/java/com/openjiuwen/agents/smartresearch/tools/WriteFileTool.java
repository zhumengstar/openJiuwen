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
 * Write file tool - adapter for FilesystemTool.writeFile.
 *
 * <p>
 * Minimal adapter layer that wraps the existing FilesystemTool implementation
 * from agent-core-java, following the principle of not reinventing the wheel.
 *
 * @since 0.2.0
 */
public final class WriteFileTool extends Tool {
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
    public WriteFileTool(FilesystemTool fsTool, String rootPath) {
        super(ToolCard.builder()
                .id("write_file")
                .name("write_file")
                .description("Write content to a file at the specified path. Creates the file if it doesn't exist, "
                        + "overwrites if it does.")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "path", Map.of(
                                        "type", "string",
                                        "description", "The path of the file to write"),
                                "content", Map.of(
                                        "type", "string",
                                        "description", "The content to write to the file")),
                        "required", List.of("path", "content")))
                .build());
        this.fsTool = fsTool;
        this.rootPath = rootPath;
    }

    @Override
    public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
        String path = args.get("path") instanceof String s ? s : null;
        String content = args.get("content") instanceof String c ? c : null;

        if (path == null || path.isBlank()) {
            return Map.of("error", "path is required");
        }
        if (content == null) {
            // 与 GrepTool 的 pattern 同口径：必填参数缺失报错，不静默置空串
            // （置空会把已有文件截断清空，且两道写门对空串零命中全放行）。
            return Map.of("error", "content is required");
        }
        if (rootPath != null) {
            java.util.Optional<String> safe = FileToolFactory.resolveWithinRoot(path, rootPath);
            if (safe.isEmpty()) {
                return Map.of("error", "path escapes workspace root: " + path);
            }
            path = safe.get();
        }

        ToolOutput output = fsTool.writeFile(path, content);
        if (output.isSuccess()) {
            // 回显相对化：FilesystemTool 的 success data 是 resolve 后的**绝对路径**——
            // 原样回显会让模型得知 work 根，此后以绝对路径写报告可字面绕过两道写门
            // （门按相对路径字面比对；守卫对根内绝对路径合法放行）。
            return Map.of("success", true, "path",
                    echoPath(String.valueOf(output.getData())));
        } else {
            return Map.of("error", output.getError());
        }
    }

    @Override
    public java.util.Iterator<Object> stream(Map<String, Object> args, Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }

    /**
     * 成功回显路径：有根时相对化（防绝对路径经回显进入模型上下文），无根原样。
     * root 与 {@code resolveWithinRoot} 同口径归一（toAbsolutePath + normalize）——
     * data 恒为 root 内的绝对路径（invoke 先过守卫才委托），relativize 不会抛；
     * 同根但在 root 外会得到 {@code ../} 前缀形态（生产不可达，且 ../ 形态会被守卫拒绝）。
     *
     * @param data FilesystemTool 返回的落盘路径串
     * @return 相对 root 的路径串（root 为空时原样返回）
     */
    private String echoPath(final String data) {
        if (rootPath == null || data == null) {
            return data;
        }
        java.nio.file.Path abs = java.nio.file.Paths.get(data);
        java.nio.file.Path root = java.nio.file.Paths.get(rootPath)
                .toAbsolutePath().normalize();
        return root.relativize(abs).toString();
    }
}