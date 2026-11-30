/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools.file;

import static com.openjiuwen.da.testsupport.ToolResults.data;
import static com.openjiuwen.da.testsupport.ToolResults.list;
import static com.openjiuwen.da.testsupport.ToolResults.map;
import static com.openjiuwen.da.testsupport.ToolResults.output;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件工具族补充行为测试：replace_all、不追加换行、glob 语义、read_file 截断与编码、
 * write_file 入参校验、grep 跳过计数、notebook_read 字符串 source 与 outputs。
 *
 * @since 0.1.3
 */
class DaFileToolsBehaviorTest {
    @TempDir
    Path tempDir;

    private SysOperation fs;

    @BeforeEach
    void setUp() {
        fs = new SysOperation(SysOperationCard.builder().id("da-file-behavior-test").name("da-file-behavior-test")
                .mode(OperationMode.LOCAL).workConfig(LocalWorkConfig.builder().workDir(tempDir.toString()).build())
                .build());
    }

    @Test
    void editFile_replaceAll_replacesEveryOccurrenceWithoutExtraNewline() throws Exception {
        Files.writeString(tempDir.resolve("dup.md"), "a DUP\nb DUP\n");
        DaFileTools.EditFileTool tool = new DaFileTools.EditFileTool(fs, tempDir);

        ToolOutput result = output(tool.invoke(Map.of("path", "dup.md", "old_string", "DUP", "new_string", "X",
                "replace_all", true), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(data(result).get("replacements")).isEqualTo(2);
        assertThat(Files.readString(tempDir.resolve("dup.md"))).as("内容按原样写回，不追加换行").isEqualTo("a X\nb X\n");
    }

    @Test
    void glob_singleStar_doesNotRecurse() throws Exception {
        Files.createDirectories(tempDir.resolve("docs/sub"));
        Files.writeString(tempDir.resolve("root.md"), "x");
        Files.writeString(tempDir.resolve("docs/notes.md"), "x");
        Files.writeString(tempDir.resolve("docs/sub/deep.md"), "x");
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        List<?> rootOnly = list(data(tool.invoke(Map.of("pattern", "*.md"), Map.of())).get("files"));
        List<?> all = list(data(tool.invoke(Map.of("pattern", "**/*.md"), Map.of())).get("files"));

        assertThat(rootOnly.stream().map(String::valueOf).toList()).containsExactly("root.md");
        assertThat(all.stream().map(String::valueOf).toList())
                .containsExactlyInAnyOrder("root.md", "docs/notes.md", "docs/sub/deep.md");
    }

    @Test
    void glob_doubleStarInMiddle_includesDirectChildren() throws Exception {
        Files.createDirectories(tempDir.resolve("docs/sub"));
        Files.writeString(tempDir.resolve("docs/a.txt"), "x");
        Files.writeString(tempDir.resolve("docs/sub/b.txt"), "x");
        Files.writeString(tempDir.resolve("other.txt"), "x");
        DaFileTools.GlobTool tool = new DaFileTools.GlobTool(fs, tempDir);

        List<?> files = list(data(tool.invoke(Map.of("pattern", "docs/**/*.txt"), Map.of())).get("files"));

        assertThat(files.stream().map(String::valueOf).toList())
                .containsExactlyInAnyOrder("docs/a.txt", "docs/sub/b.txt");
    }

    @Test
    void readFile_longLines_cappedByEstimatedTokensBelowSummaryThreshold() throws Exception {
        // 一页按估算 token 截在模型摘要门槛之下：否则长行文件每读一页都触发 core 的模型摘要
        String ascii = "x".repeat(99) + "\n";
        String han = "电".repeat(50) + "\n";
        Files.writeString(tempDir.resolve("wide.log"), ascii.repeat(3000));
        Files.writeString(tempDir.resolve("wide-zh.txt"), han.repeat(3000));
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        Map<String, Object> page = data(tool.invoke(Map.of("path", "wide.log"), Map.of()));
        Map<String, Object> zh = data(tool.invoke(Map.of("path", "wide-zh.txt", "offset", 10, "limit", 2000),
                Map.of()));

        assertThat(page.get("truncated")).isEqualTo(true);
        assertThat(page.get("nextOffset")).isEqualTo(320);
        assertThat(zh.get("nextOffset")).as("汉字按 2 token 估：每行 101 token，79 行").isEqualTo(89);
    }

    @Test
    void readFile_withoutPagination_capsAtDefaultLinesWithNextOffset() throws Exception {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 2500; i++) {
            text.append("row ").append(i).append('\n');
        }
        Files.writeString(tempDir.resolve("big.txt"), text.toString());
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        Map<String, Object> first = data(tool.invoke(Map.of("path", "big.txt"), Map.of()));
        Map<String, Object> rest = data(tool.invoke(Map.of("path", "big.txt", "offset", 2000), Map.of()));

        assertThat(first.get("truncated")).isEqualTo(true);
        assertThat(first.get("totalLines")).isEqualTo(2500);
        assertThat(first.get("nextOffset")).isEqualTo(2000);
        assertThat(String.valueOf(first.get("content"))).as("续读提示写进正文（core 只把 content 交给模型）")
                .startsWith("row 0\n")
                .endsWith("row 1999\n"
                        + "[truncated: showing lines 1-2000 of 2500; call read_file with offset=2000 to continue]");
        assertThat(rest.get("truncated")).isEqualTo(false);
        assertThat(String.valueOf(rest.get("content"))).startsWith("row 2000\n").endsWith("row 2499\n");
    }

    @Test
    void readFile_gbkText_decodedAndBinaryRejected() throws Exception {
        Files.write(tempDir.resolve("gbk.txt"), "GBK_MARKER 这是GBK编码的中文\n".getBytes(Charset.forName("GBK")));
        byte[] blob = new byte[512];
        for (int i = 0; i < blob.length; i++) {
            blob[i] = (byte) i;
        }
        Files.write(tempDir.resolve("blob.bin"), blob);
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        ToolOutput gbk = output(tool.invoke(Map.of("path", "gbk.txt"), Map.of()));
        ToolOutput binary = output(tool.invoke(Map.of("path", "blob.bin"), Map.of()));

        assertThat(gbk.isSuccess()).isTrue();
        assertThat(String.valueOf(data(gbk).get("content"))).contains("GBK_MARKER 这是GBK编码的中文");
        assertThat(binary.isSuccess()).isFalse();
        assertThat(binary.getError()).contains("binary file");
    }

    @Test
    void readFile_missingFile_errorDoesNotLeakAbsolutePath() {
        DaFileTools.ReadFilePagedTool tool = new DaFileTools.ReadFilePagedTool(fs, tempDir);

        ToolOutput result = output(tool.invoke(Map.of("path", "docs/no-such.txt"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).doesNotContain(tempDir.toAbsolutePath().toString())
                .isEqualTo("file not found: docs/no-such.txt");
    }

    @Test
    void writeFile_missingContentRejected_emptyStringAllowed() throws Exception {
        DaWriteGrepTools.WriteFileTool tool = new DaWriteGrepTools.WriteFileTool(fs, tempDir.toString());
        Map<String, Object> noContent = new HashMap<>();
        noContent.put("path", "out/none.txt");

        ToolOutput missing = output(tool.invoke(noContent, Map.of()));
        ToolOutput empty = output(tool.invoke(Map.of("path", "out/empty.txt", "content", ""), Map.of()));

        assertThat(missing.isSuccess()).isFalse();
        assertThat(missing.getError()).contains("content is required");
        assertThat(Files.exists(tempDir.resolve("out/none.txt"))).isFalse();
        assertThat(empty.isSuccess()).isTrue();
        assertThat(Files.size(tempDir.resolve("out/empty.txt"))).isZero();
        assertThat(data(empty).get("path")).isEqualTo("out/empty.txt");
    }

    @Test
    void grep_reportsSkippedFilesAndReadsGbkAndLog() throws Exception {
        Files.writeString(tempDir.resolve("data.log"), "TOKEN in log\n");
        Files.write(tempDir.resolve("gbk.txt"), "TOKEN 中文\n".getBytes(Charset.forName("GBK")));
        Files.write(tempDir.resolve("pic.png"), new byte[] {1, 2, 3});
        DaWriteGrepTools.GrepTool tool = new DaWriteGrepTools.GrepTool(tempDir.toString());

        Map<String, Object> result = data(tool.invoke(Map.of("pattern", "TOKEN"), Map.of()));

        assertThat(result.get("matches")).isEqualTo(2L);
        assertThat(result.get("results").toString()).contains("data.log").contains("gbk.txt");
        assertThat(map(result.get("skipped")).get("unsupportedType")).isEqualTo(1);
    }

    @Test
    void notebookRead_stringSourceAndOutputsReturned_maxCellsCapped() throws Exception {
        String notebook = "{\"cells\":["
                + "{\"cell_type\":\"markdown\",\"source\":\"# TITLE_STRING_SOURCE\"},"
                + "{\"cell_type\":\"code\",\"source\":[\"print(1)\\n\",\"x = 2\"],"
                + "\"outputs\":[{\"output_type\":\"stream\",\"text\":[\"STREAM_OUT\\n\"]},"
                + "{\"output_type\":\"execute_result\",\"data\":{\"text/plain\":\"RESULT_42\"}}]}"
                + "],\"nbformat\":4}";
        Files.writeString(tempDir.resolve("nb.ipynb"), notebook);
        DaWriteGrepTools.NotebookReadTool tool = new DaWriteGrepTools.NotebookReadTool(fs, tempDir);

        List<?> cells = list(data(tool.invoke(Map.of("path", "nb.ipynb", "max_cells", 100000), Map.of())).get("cells"));

        assertThat(map(cells.get(0)).get("source")).isEqualTo("# TITLE_STRING_SOURCE");
        assertThat(map(cells.get(1)).get("source")).isEqualTo("print(1)\nx = 2");
        assertThat(String.valueOf(map(cells.get(1)).get("outputs"))).contains("STREAM_OUT").contains("RESULT_42");
    }

    @Test
    void notebookRead_brokenJson_errorHidesParserInternals() throws Exception {
        Files.writeString(tempDir.resolve("broken.ipynb"), "{\"cells\": [ {\"cell_type\": \"code\"");
        DaWriteGrepTools.NotebookReadTool tool = new DaWriteGrepTools.NotebookReadTool(fs, tempDir);

        ToolOutput result = output(tool.invoke(Map.of("path", "broken.ipynb"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).doesNotContain("StreamReadFeature").doesNotContain("Source:");
    }
}
