/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/**
 * 文件工具路径包含守卫测试（安全防线）——FilesystemTool（agent-core 0.1.16）
 * 的 resolve 无包含检查，绝对路径与 {@code ..} 前缀均可逃出 work 根。
 * 四个工具适配器在委托前经 {@code FileToolFactory.resolveWithinRoot} 守卫。
 *
 * <p>mutation：去掉守卫调用 → 越界路径会直接透传给 FilesystemTool → 用例红。
 */
class FileToolPathContainmentTest {
    @TempDir
    Path root;

    @Test
    void resolveWithinRootAllowsRelativePathsInside() {
        assertThat(FileToolFactory.resolveWithinRoot("out/rpt1.md", root.toString()))
                .isPresent();
        assertThat(FileToolFactory.resolveWithinRoot("./out/rpt1.md", root.toString()))
                .isPresent();
    }

    @Test
    void resolveWithinRootRejectsAbsolutePaths() {
        assertThat(FileToolFactory.resolveWithinRoot("/etc/passwd", root.toString()))
                .as("绝对路径不得逃出根").isEmpty();
    }

    @Test
    void resolveWithinRootRejectsParentTraversal() {
        assertThat(FileToolFactory.resolveWithinRoot("../../etc/passwd", root.toString()))
                .as(".. 前缀不得逃出根").isEmpty();
        assertThat(FileToolFactory.resolveWithinRoot("out/../../../etc", root.toString()))
                .isEmpty();
    }

    @Test
    void writeToolRejectsEscapingPath() {
        WriteFileTool tool = new WriteFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of(
                "path", "/etc/passwd", "content", "test"), java.util.Map.of());
        assertThat(String.valueOf(result))
                .as("绝对路径写应被路径包含守卫拒绝").contains("escapes workspace root");
    }

    @Test
    void readToolRejectsEscapingPath() {
        ReadFileTool tool = new ReadFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of("path", "../../secret"),
                java.util.Map.of());
        assertThat(String.valueOf(result))
                .contains("escapes workspace root");
    }

    @Test
    void writeToolAllowsNormalPathInsideRoot() {
        WriteFileTool tool = new WriteFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of(
                "path", "out/test.md", "content", "hello"), java.util.Map.of());
        assertThat(String.valueOf(result))
                .as("根内正常路径应成功").contains("success");
    }

    @Test
    void writeToolRequiresContentAndDoesNotTruncateExistingFile() throws Exception {
        // 预置已有内容的文件——缺 content 的 write 不得静默置空串把它截断清空
        // （与 GrepTool 的 pattern 同口径：必填缺失报错）
        Path existing = root.resolve("out/rpt1.md");
        java.nio.file.Files.createDirectories(existing.getParent());
        java.nio.file.Files.writeString(existing, "已有内容，不得清空");
        WriteFileTool tool = new WriteFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of("path", "out/rpt1.md"),
                java.util.Map.of());
        assertThat(String.valueOf(result))
                .as("缺 content 必须报错（旧实现静默写空串清空文件，两道写门对空串零命中全放行）")
                .contains("content is required");
        assertThat(java.nio.file.Files.readString(existing))
                .as("已有文件不得被截断").isEqualTo("已有内容，不得清空");
    }

    @Test
    void writeSuccessEchoesRelativePathNotAbsolute() {
        // 回显相对化锁：FilesystemTool 的 success data 是绝对路径——原样回显会让模型
        // 得知 work 根，此后以绝对路径写报告可字面绕过两道写门（门按相对路径比对）
        WriteFileTool tool = new WriteFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of(
                "path", "out/echo.md", "content", "x"), java.util.Map.of());
        String echoed = String.valueOf(((java.util.Map<?, ?>) result).get("path"));
        assertThat(echoed)
                .as("成功回显必须是相对路径（不得向模型暴露 work 绝对根）")
                .doesNotStartWith("/")
                .isEqualTo("out/echo.md");
    }

    @Test
    void writeEchoStaysRelativeEvenWithRelativeRootString() throws Exception {
        // 相对 root 串（Builder.work 不强制绝对）：守卫侧 toAbsolutePath 归一后 data 为
        // 绝对路径——echoPath 必须同样归一 root 再 relativize，否则混合形态回退原样
        // 回显（把 work 绝对根泄给模型）。落在 target/（gitignore）并清理。
        String relRoot = "target/sr-relroot-" + System.nanoTime();
        java.nio.file.Path cwdRoot = java.nio.file.Path.of(relRoot).toAbsolutePath().normalize();
        java.nio.file.Files.createDirectories(cwdRoot.resolve("out"));
        WriteFileTool tool = new WriteFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(relRoot), relRoot);
        try {
            Object result = tool.invoke(java.util.Map.of(
                    "path", "out/x.md", "content", "x"), java.util.Map.of());
            String echoed = String.valueOf(((java.util.Map<?, ?>) result).get("path"));
            assertThat(echoed)
                    .as("相对 root 串下回显也不得暴露绝对路径（echoPath 须与守卫同口径归一 root）")
                    .doesNotStartWith("/")
                    .isEqualTo("out/x.md");
        } finally {
            try (var walk = java.nio.file.Files.walk(cwdRoot)) {
                walk.sorted(java.util.Comparator.reverseOrder())
                        .forEach(t -> t.toFile().delete());
            } catch (java.io.IOException e) {
                // 清理失败不打断测试
            }
        }
    }

    @Test
    void blankPathIsRejectedByAllFourFileTools() {
        // 空白路径判缺口径一致性：read/list/grep/write 四件套同拒绝
        // （write 的 path 谓词曾漏统一，空白串会以字面 " " 文件名落盘）
        com.openjiuwen.harness.tools.FilesystemTool fs =
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString());
        assertThat(String.valueOf(new ReadFileTool(fs, root.toString())
                .invoke(java.util.Map.of("path", " "), java.util.Map.of())))
                .contains("path is required");
        assertThat(String.valueOf(new ListDirTool(fs, root.toString())
                .invoke(java.util.Map.of("path", " "), java.util.Map.of())))
                .contains("path is required");
        assertThat(String.valueOf(new GrepTool(fs, root.toString())
                .invoke(java.util.Map.of("path", " ", "pattern", "x"), java.util.Map.of())))
                .contains("path is required");
        assertThat(String.valueOf(new WriteFileTool(fs, root.toString())
                .invoke(java.util.Map.of("path", " ", "content", "x"), java.util.Map.of())))
                .contains("path is required");
        assertThat(java.nio.file.Files.exists(root.resolve(" ")))
                .as("空白名文件不得被创建").isFalse();
    }

    @Test
    void grepToolRejectsEscapingPath() {
        GrepTool tool = new GrepTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of(
                "path", "/etc", "pattern", "secret"), java.util.Map.of());
        assertThat(String.valueOf(result))
                .as("grep 绝对路径应被守卫拒绝").contains("escapes workspace root");
    }

    @Test
    void listDirToolRejectsEscapingPath() {
        ListDirTool tool = new ListDirTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of(
                "path", "../../"), java.util.Map.of());
        assertThat(String.valueOf(result))
                .as("list_dir .. 路径应被守卫拒绝").contains("escapes workspace root");
    }

    @Test
    void symlinkEscapeRejected() throws Exception {
        java.nio.file.Path link = root.resolve("escape_link");
        java.nio.file.Files.createSymbolicLink(link, java.nio.file.Path.of("/tmp"));
        ReadFileTool tool = new ReadFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of("path", "escape_link/secret"),
                java.util.Map.of());
        assertThat(String.valueOf(result))
                .as("symlink 指向根外，读取应被拒").contains("escapes workspace root");
    }

    @Test
    void multiLevelMissingPathThroughSymlinkRejected() throws Exception {
        java.nio.file.Path outside = java.nio.file.Files.createTempDirectory("sr-outside");
        java.nio.file.Path link = root.resolve("deep_link");
        java.nio.file.Files.createSymbolicLink(link, outside);
        WriteFileTool tool = new WriteFileTool(
                new com.openjiuwen.harness.tools.FilesystemTool(root.toString()),
                root.toString());
        Object result = tool.invoke(java.util.Map.of(
                "path", "deep_link/newsub/x.md", "content", "evil"), java.util.Map.of());
        assertThat(String.valueOf(result))
                .as("多级缺失路径穿过 symlink，写应被拒").contains("escapes workspace root");
    }
}