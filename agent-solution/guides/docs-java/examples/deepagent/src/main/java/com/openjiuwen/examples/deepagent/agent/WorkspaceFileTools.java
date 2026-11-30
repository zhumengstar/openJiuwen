/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.deepagent.agent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Restricts read, write, and list operations to Markdown files in one workspace root.
 *
 * @since 2026-09-24
 */
public final class WorkspaceFileTools {
    private final Path root;

    private WorkspaceFileTools(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /**
     * Builds the read/write/list tool trio bound to the given workspace root.
     *
     * @param workspaceRoot 工作区目录（不存在时自动创建）
     * @return 三个工作区工具（read/write/list）的不可变列表
     */
    public static List<Object> create(Path workspaceRoot) {
        WorkspaceFileTools workspace = new WorkspaceFileTools(workspaceRoot);
        workspace.ensureRoot();
        return List.of(
                workspace.readFileTool(),
                workspace.writeFileTool(),
                workspace.listFilesTool());
    }

    private Tool readFileTool() {
        ToolCard card = ToolCard.builder()
                .id("workspace_read_file")
                .name("read_file")
                .description("Read one Markdown file from the workspace")
                .inputParams(fileInputSchema())
                .build();
        return new LocalFunction(card, inputs -> readFile(String.valueOf(inputs.get("file_path"))));
    }

    private Tool writeFileTool() {
        ToolCard card = ToolCard.builder()
                .id("workspace_write_file")
                .name("write_file")
                .description("Create or replace one Markdown file in the workspace")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "file_path", Map.of("type", "string"),
                                "content", Map.of("type", "string")),
                        "required", List.of("file_path", "content")))
                .build();
        return new LocalFunction(card, inputs -> writeFile(
                String.valueOf(inputs.get("file_path")),
                String.valueOf(inputs.get("content"))));
    }

    private Tool listFilesTool() {
        ToolCard card = ToolCard.builder()
                .id("workspace_list_files")
                .name("list_files")
                .description("List Markdown files in the workspace")
                .inputParams(Map.of("type", "object", "properties", Map.of()))
                .build();
        return new LocalFunction(card, inputs -> listFiles());
    }

    private Map<String, Object> readFile(String relativePath) {
        try {
            Path target = resolveAllowed(relativePath);
            if (!Files.isRegularFile(target)) {
                return failure(relativePath + " does not exist");
            }
            return Map.of(
                    "success", true,
                    "file_path", relativePath,
                    "content", Files.readString(target, StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException exception) {
            return failure(exception.getMessage());
        }
    }

    private Map<String, Object> writeFile(String relativePath, String content) {
        try {
            Path target = resolveAllowed(relativePath);
            Files.writeString(
                    target,
                    content,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            return Map.of(
                    "success", true,
                    "file_path", relativePath,
                    "absolute_path", target.toString());
        } catch (IOException | IllegalArgumentException exception) {
            return failure(exception.getMessage());
        }
    }

    private Map<String, Object> listFiles() {
        List<String> existingFiles = new ArrayList<>();
        try (var paths = Files.list(root)) {
            paths.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".md"))
                    .sorted()
                    .forEach(existingFiles::add);
        } catch (IOException exception) {
            return failure(exception.getMessage());
        }
        return Map.of("success", true, "files", existingFiles);
    }

    private static Map<String, Object> fileInputSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of("file_path", Map.of(
                        "type", "string",
                        "description", "Workspace-relative Markdown file name")),
                "required", List.of("file_path"));
    }

    private Path resolveAllowed(String relativePath) {
        if (relativePath == null || relativePath.isBlank() || !relativePath.endsWith(".md")) {
            throw new IllegalArgumentException("Only Markdown files are allowed: " + relativePath);
        }
        Path target = root.resolve(relativePath).normalize();
        if (!target.startsWith(root) || !root.equals(target.getParent())) {
            throw new IllegalArgumentException("Path escapes the workspace: " + relativePath);
        }
        return target;
    }

    private void ensureRoot() {
        try {
            Files.createDirectories(root);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot create workspace: " + root, exception);
        }
    }

    private static Map<String, Object> failure(String message) {
        String errorMessage = message == null ? "unknown file error" : message;
        return Map.of("success", false, "error", errorMessage);
    }
}
