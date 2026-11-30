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
 * write_file、输出目录和 grep 的行级行为测试，覆盖结构化 results[]、正则、maxResults、白名单和截断标记。
 */
class DaWriteGrepToolsTest {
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
     * 取列表元素为 Map（先检查实际类型）。
     *
     * @param list 列表
     * @param index 下标
     * @return 元素 Map（类型不符抛 AssertionError）
     */
    private static Map<?, ?> listMapAt(final List<?> list, final int index) {
        if (list.get(index) instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected map at " + index + " but was: " + list.get(index));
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
    void writeFileCreatesThenOverwrites() throws Exception {
        DaWriteGrepTools.WriteFileTool tool =
                new DaWriteGrepTools.WriteFileTool(fs, tempDir.toString());

        ToolOutput first = asToolOutput(tool.invoke(Map.of(
                "path", "report.md", "content", "# v1"), Map.of()));
        ToolOutput second = asToolOutput(tool.invoke(Map.of(
                "path", "report.md", "content", "# v2"), Map.of()));

        assertThat(first.isSuccess()).isTrue();
        assertThat(second.isSuccess()).as("同名文件应被覆盖").isTrue();
        String path = String.valueOf((dataMap(second)).get("path"));
        assertThat(path).as("无前缀无时间戳，返回相对工作区的路径").isEqualTo("report.md");
        assertThat(Files.readString(tempDir.resolve("report.md"))).as("内容按原样落盘").isEqualTo("# v2");
    }

    @Test
    void writeFileRejectsPathTraversal() throws Exception {
        DaWriteGrepTools.WriteFileTool tool =
                new DaWriteGrepTools.WriteFileTool(fs, tempDir.toString());
        java.nio.file.Path outside = tempDir.resolveSibling("da-escape-probe.txt");
        java.nio.file.Files.deleteIfExists(outside);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "path", "../da-escape-probe.txt", "content", "x"), Map.of()));

        assertThat(java.nio.file.Files.exists(outside))
                .as("路径穿越不得在工作区外创建文件").isFalse();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("outside the workspace root");
    }

    @Test
    void writeFileRequiresPath() {
        DaWriteGrepTools.WriteFileTool tool = new DaWriteGrepTools.WriteFileTool(fs, "");

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("path is required");
    }

    /**
     * grep 对缺失根目录应立即失败，不得返回成功和零匹配，避免被误判为没有内容。
     */
    @Test
    void grepOnMissingRootFailsFastInsteadOfZeroMatches() {
        String missing = tempDir.resolve("never-created").toString();
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(missing);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "any"), Map.of()));

        assertThat(result.isSuccess()).as("缺失根目录应立即失败").isFalse();
        assertThat(result.getError()).contains("path not found");
    }

    /**
     * 单文件 grep 是合法用法（schema 收 File or directory）——文件存在时正常
     * 搜索（fail-fast 判定用 exists 不用 isDirectory 的行为锁）。
     *
     * @throws Exception 文件写入失败
     */
    @Test
    void grepOnSingleFileStillWorks() throws Exception {
        Files.writeString(tempDir.resolve("one.log"), "alpha\nbeta-gamma\n");
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(
                tool.invoke(Map.of("pattern", "beta", "path", "one.log"), Map.of()));

        assertThat(result.isSuccess()).as("单文件 grep 应正常工作").isTrue();
        assertThat(String.valueOf(dataMap(result))).contains("beta");
    }

    @Test
    void grepReturnsLineLevelMatches() throws Exception {
        Files.writeString(tempDir.resolve("data.txt"), "hello world\nfoo bar\nhello again");
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "hello"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("matches")).isEqualTo(2L);
        assertThat(dataBool(data, "truncated")).isFalse();
        List<?> results = dataListKey(data, "results");
        assertThat(results).hasSize(2);
        Map<?, ?> first = listMapAt(results, 0);
        assertThat(first.get("file")).isEqualTo("data.txt");
        assertThat(first.get("line")).isEqualTo(1);
        assertThat(first.get("content")).isEqualTo("hello world");
        Map<?, ?> second = listMapAt(results, 1);
        assertThat(second.get("line")).isEqualTo(3);
        assertThat(second.get("content")).isEqualTo("hello again");
    }

    @Test
    void grepMatchesRegexPattern() throws Exception {
        Files.writeString(tempDir.resolve("notes.md"), "cat\ncot\ncoat");
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "co(at)?"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat((dataMap(result)).get("matches")).isEqualTo(2L);
    }

    @Test
    void grepInvalidRegexRejected() {
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "([unclosed"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("invalid regex");
    }

    @Test
    void grepZeroMatchesSucceedsWithEmptyResults() throws Exception {
        Files.writeString(tempDir.resolve("data.txt"), "alpha\nbeta");
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "gamma"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("matches")).isEqualTo(0L);
        assertThat(dataListKey(data, "results")).isEmpty();
    }

    @Test
    void grepMaxResultsCapsWithTruncatedFlag() throws Exception {
        Files.writeString(tempDir.resolve("data.txt"), "hit\nmiss\nhit\nmiss\nhit");
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "hit", "maxResults", 2), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("matches")).as("真实命中计数不被返回上限掩盖").isEqualTo(3L);
        assertThat(dataListKey(data, "results")).hasSize(2);
        assertThat(dataBool(data, "truncated")).isTrue();
    }

    @Test
    void grepSkipsNonWhitelistedExtensions() throws Exception {
        Files.writeString(tempDir.resolve("data.bin"), "hello from binary-ish");
        Files.writeString(tempDir.resolve("data.txt"), "hello from text");
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "hello"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        List<?> results = dataListKey(dataMap(result), "results");
        assertThat(results).hasSize(1);
        assertThat(listMapAt(results, 0).get("file")).isEqualTo("data.txt");
    }

    @Test
    void grepPathParamScopesSearch() throws Exception {
        Files.createDirectories(tempDir.resolve("sub"));
        Files.writeString(tempDir.resolve("sub/inner.txt"), "hello inner");
        Files.writeString(tempDir.resolve("outer.txt"), "hello outer");
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "hello", "path", "sub"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        List<?> results = dataListKey(dataMap(result), "results");
        assertThat(results).hasSize(1);
        assertThat(listMapAt(results, 0).get("file")).isEqualTo("sub/inner.txt");
    }

    @Test
    void grepPathOutsideRootRejected() {
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "x", "path", "../outside"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("outside the workspace root");
    }

    @Test
    void grepLongLineTruncatedWithMarker() throws Exception {
        Files.writeString(tempDir.resolve("long.txt"), "x".repeat(600) + "needle" + "y".repeat(600));
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", "needle"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        List<?> results = dataListKey(dataMap(result), "results");
        assertThat(results).hasSize(1);
        String content = String.valueOf(listMapAt(results, 0).get("content"));
        assertThat(content).endsWith("...[truncated]");
        assertThat(content.length()).isLessThanOrEqualTo(500 + "...[truncated]".length());
    }

    @Test
    void grepEmptyPatternRejected() {
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("pattern", ""), Map.of()));

        assertThat(result.isSuccess()).isFalse();
    }
}
