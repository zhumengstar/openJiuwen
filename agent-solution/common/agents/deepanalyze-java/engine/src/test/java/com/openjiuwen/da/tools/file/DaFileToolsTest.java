/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools.file;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 文件工具行为测试，覆盖 edit_file、glob 和 read_file 分页；每个工具均覆盖成功与失败场景。
 */
class DaFileToolsTest {
    @TempDir
    Path tempDir;

    private com.openjiuwen.core.sysop.SysOperation fs;

    /**
     * 工具 invoke 返回值转 ToolOutput 信封（类型不符抛 AssertionError）。
     *
     * @param raw 工具 invoke 返回值
     * @return ToolOutput 信封（类型不符抛 AssertionError）
     */
    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    /**
     * 取 data 为 Map（先检查实际类型）。
     *
     * @param result 工具信封
     * @return data Map（类型不符抛 AssertionError）
     */
    private static Map<?, ?> dataMap(final ToolOutput result) {
        if (result.getData() instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected map data but was: "
                + (result.getData() == null ? "null" : result.getData().getClass()));
    }

    /**
     * 取键值为布尔（先检查实际类型）。
     *
     * @param data data Map
     * @param key 键名
     * @return 布尔值（类型不符抛 AssertionError）
     */
    private static boolean dataBool(final Map<?, ?> data, final String key) {
        if (data.get(key) instanceof Boolean value) {
            return value;
        }
        throw new AssertionError("expected boolean for " + key + " but was: " + data.get(key));
    }

    /**
     * 取键值为列表（先检查实际类型）。
     *
     * @param data data Map
     * @param key 键名
     * @return 列表（类型不符抛 AssertionError）
     */
    private static List<?> dataListKey(final Map<?, ?> data, final String key) {
        if (data.get(key) instanceof List<?> list) {
            return list;
        }
        throw new AssertionError("expected list for " + key + " but was: " + data.get(key));
    }

    /**
     * 取键值（先检查实际类型；用于断言 null 的场景）。
     *
     * @param data data Map
     * @param key 键名
     * @return 键值（可能为 null）
     */
    private static Object dataValue(final Map<?, ?> data, final String key) {
        return data.get(key);
    }

    @BeforeEach
    void setUp() {
        fs = new com.openjiuwen.core.sysop.SysOperation(
                com.openjiuwen.core.sysop.SysOperationCard.builder()
                        .id("da-file-test").name("da-file-test")
                        .mode(com.openjiuwen.core.sysop.OperationMode.LOCAL)
                        .workConfig(com.openjiuwen.core.sysop.config.LocalWorkConfig.builder()
                                .workDir(tempDir.toString()).build())
                        .build());
    }

    @Test
    void editFileReplacesUniqueMatch() throws Exception {
        Files.writeString(tempDir.resolve("hello.txt"), "Hello World Foo");
        DaFileTools.EditFileTool tool = new DaFileTools.EditFileTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "path", "hello.txt", "old_string", "World", "new_string", "OpenJiuwen"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(Files.readString(tempDir.resolve("hello.txt"))).contains("Hello OpenJiuwen Foo");
    }

    @Test
    void editFileRejectsMultipleMatches() throws Exception {
        Files.writeString(tempDir.resolve("dup.txt"), "abc abc abc");
        DaFileTools.EditFileTool tool = new DaFileTools.EditFileTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "path", "dup.txt", "old_string", "abc", "new_string", "xyz"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("multiple times");
    }

    @Test
    void editFileRejectsNotFound() throws Exception {
        Files.writeString(tempDir.resolve("a.txt"), "hello");
        DaFileTools.EditFileTool tool = new DaFileTools.EditFileTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "path", "a.txt", "old_string", "nonexistent", "new_string", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("not found");
    }

    @Test
    void editFileRejectsPathTraversal() throws Exception {
        Files.writeString(tempDir.resolveSibling("da-guard-probe.txt"), "outer secret");
        DaFileTools.EditFileTool tool = new DaFileTools.EditFileTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "path", "../da-guard-probe.txt", "old_string", "secret",
                "new_string", "PWNED"), Map.of()));

        assertThat(result.isSuccess()).as("越界守卫拒绝 edit_file 穿越").isFalse();
        assertThat(result.getError()).contains("outside the workspace root");
        assertThat(Files.readString(tempDir.resolveSibling("da-guard-probe.txt")))
                .doesNotContain("PWNED");
        Files.deleteIfExists(tempDir.resolveSibling("da-guard-probe.txt"));
    }

    @Test
    void readFileRejectsPathTraversal() throws Exception {
        Files.writeString(tempDir.resolveSibling("da-guard-probe.txt"), "outer secret");
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(
                Map.of("path", "../da-guard-probe.txt"), Map.of()));

        assertThat(result.isSuccess()).as("越界守卫拒绝 read_file 穿越").isFalse();
        assertThat(result.getError()).contains("outside the workspace root");
        Files.deleteIfExists(tempDir.resolveSibling("da-guard-probe.txt"));
    }

    @Test
    void globFindsMatchingFiles() throws Exception {
        Files.writeString(tempDir.resolve("readme.md"), "# Test");
        Files.createDirectories(tempDir.resolve("src"));
        Files.writeString(tempDir.resolve("src/Main.java"), "class Main {}");
        Files.createDirectories(tempDir.resolve("src/deep"));
        Files.writeString(tempDir.resolve("src/deep/Util.java"), "class Util {}");
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "**/*.java"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        List<?> files = dataListKey(data, "files");
        assertThat(files).hasSize(2);
        assertThat(files.toString()).contains("Main.java").contains("Util.java");
        assertThat(data.get("totalFiles")).isEqualTo(2L);
        assertThat(dataBool(data, "truncated")).isFalse();
    }

    /**
     * glob 对缺失根目录应立即失败，不得返回成功和空列表，避免被误判为没有文件。
     */
    @Test
    void globOnMissingRootFailsFastInsteadOfEmptySuccess() {
        Path missing = tempDir.resolve("never-created-dir");
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, missing);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "**/*"), Map.of()));

        assertThat(result.isSuccess()).as("缺失根目录应立即失败").isFalse();
        assertThat(result.getError()).contains("directory not found");
    }

    @Test
    void globSortsByModifiedTimeNewestFirst() throws Exception {
        Path oldFile = tempDir.resolve("old.md");
        Path newFile = tempDir.resolve("new.md");
        Files.writeString(oldFile, "old");
        Files.writeString(newFile, "new");
        Files.setLastModifiedTime(oldFile,
                java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2020-01-01T00:00:00Z")));
        Files.setLastModifiedTime(newFile,
                java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2030-01-01T00:00:00Z")));
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "*.md"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        List<?> files = dataListKey(dataMap(result), "files");
        assertThat(files).hasSize(2);
        assertThat(files.get(0)).isEqualTo("new.md");
        assertThat(files.get(1)).isEqualTo("old.md");
    }

    @Test
    void globReportsTruncationWithTotalCount() throws Exception {
        for (int i = 0; i < 205; i++) {
            Files.writeString(tempDir.resolve("f" + i + ".txt"), "x");
        }
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "*.txt"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("totalFiles")).isEqualTo(205L);
        assertThat(dataListKey(data, "files")).hasSize(200);
        assertThat(dataBool(data, "truncated")).isTrue();
    }

    @Test
    void globPathParamScopesSearch() throws Exception {
        Files.createDirectories(tempDir.resolve("sub"));
        Files.writeString(tempDir.resolve("sub/inner.txt"), "in");
        Files.writeString(tempDir.resolve("outer.txt"), "out");
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "*.txt", "path", "sub"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        List<?> scoped = dataListKey(dataMap(result), "files");
        assertThat(scoped).hasSize(1);
        assertThat(scoped.get(0)).isEqualTo("sub/inner.txt");
    }

    @Test
    void globPathOutsideRootRejected() {
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "*", "path", "../outside"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("outside the workspace root");
    }

    @Test
    void globEmptyPatternRejected() {
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", ""), Map.of()));

        assertThat(result.isSuccess()).isFalse();
    }

    @Test
    void readFileFullContentWithoutPagination() throws Exception {
        Files.writeString(tempDir.resolve("full.txt"), "line1\nline2\nline3");
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("path", "full.txt"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(String.valueOf((dataMap(result)).get("content")))
                .isEqualTo("line1\nline2\nline3");
    }

    @Test
    void readFileWithOffsetAndLimit() throws Exception {
        Files.writeString(tempDir.resolve("paged.txt"), "L0\nL1\nL2\nL3\nL4\nL5");
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "path", "paged.txt", "offset", 2, "limit", 2), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(String.valueOf(data.get("content")))
                .isEqualTo("L2\nL3\n[truncated: showing lines 3-4 of 6; call read_file with offset=4 to continue]");
        assertThat(data.get("offset")).isEqualTo(2);
    }

    @Test
    void readFileOffsetBeyondLength() throws Exception {
        Files.writeString(tempDir.resolve("short.txt"), "only one line");
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "path", "short.txt", "offset", 100), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("beyond");
    }
}
