/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.tools.file.DaFileTools;
import com.openjiuwen.da.tools.file.DaWriteGrepTools;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 会话工作区工具接线测试——会话段重定位（写/读/list 落在 {base}/{sid}/ 下）、
 * 跨会话隔离、.push 保留区拒绝（LOCAL sysop 通道，临时目录承载）。
 */
class DaSessionWorkspaceToolsTest {
    @TempDir
    Path baseRoot;

    private com.openjiuwen.core.sysop.SysOperation sysop;

    @BeforeEach
    void setUp() {
        sysop = new com.openjiuwen.core.sysop.SysOperation(
                com.openjiuwen.core.sysop.SysOperationCard.builder()
                        .id("da-session-ws-test").name("da-session-ws-test")
                        .mode(com.openjiuwen.core.sysop.OperationMode.LOCAL)
                        .workConfig(com.openjiuwen.core.sysop.config.LocalWorkConfig.builder()
                                .workDir(baseRoot.toString()).build())
                        .build());
        DaToolContextHolder.set(new DaToolContext("s1", "default-user", List.of()));
    }

    @AfterEach
    void tearDown() {
        DaToolContextHolder.clear();
    }

    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    @Test
    void writeFileLandsUnderSessionSegmentAndIsReadable() {
        DaWriteGrepTools.WriteFileTool writer = new DaWriteGrepTools.WriteFileTool(sysop,
                baseRoot.toString());

        ToolOutput written = asToolOutput(writer.invoke(
                Map.of("path", "note.md", "content", "session body"), Map.of()));

        assertThat(written.isSuccess()).isTrue();
        Path expected = baseRoot.resolve("s1").resolve("note.md");
        assertThat(Files.exists(expected)).as("写入落在会话段下").isTrue();

        DaFileTools.ReadFilePagedTool reader = new DaFileTools.ReadFilePagedTool(sysop, baseRoot);
        ToolOutput read = asToolOutput(reader.invoke(Map.of("path", "note.md"), Map.of()));
        assertThat(String.valueOf(((Map<?, ?>) read.getData()).get("content")))
                .as("内容按原样落盘，不追加换行").isEqualTo("session body");
    }

    @Test
    void dotPathSessionIdsCannotEscapeOrShareBase() {
        for (String hostile : new String[] {"..", ".", ""}) {
            DaToolContextHolder.clear();
            DaToolContextHolder.set(new DaToolContext(hostile, "default-user", List.of()));
            Path effective = DaSessionWorkspace.effectiveRoot(baseRoot);
            String baseText = baseRoot.toAbsolutePath().normalize().toString();
            assertThat(effective.toString()).as("sid=%s 生效根仍在基础根内且不等于裸穿越段",
                    hostile).startsWith(baseText);
            assertThat(effective.resolve("x.md").normalize().toString())
                    .as("sid=%s 解析后不逃出基础根", hostile).startsWith(baseText);
        }
    }

    @Test
    void sessionsAreIsolatedBySegment() {
        DaWriteGrepTools.WriteFileTool writer = new DaWriteGrepTools.WriteFileTool(sysop,
                baseRoot.toString());
        writer.invoke(Map.of("path", "a.md", "content", "from s1"), Map.of());

        DaToolContextHolder.clear();
        DaToolContextHolder.set(new DaToolContext("s2", "default-user", List.of()));

        DaFileTools.ReadFilePagedTool reader = new DaFileTools.ReadFilePagedTool(sysop, baseRoot);
        ToolOutput read = asToolOutput(reader.invoke(Map.of("path", "a.md"), Map.of()));

        assertThat(read.isSuccess()).as("他会话文件不可见（读失败）").isFalse();
        assertThat(Files.exists(baseRoot.resolve("s1").resolve("a.md"))).isTrue();
    }

    @Test
    void pushAreaIsRejectedByFileTools() throws Exception {
        Path pushArea = baseRoot.resolve("s1").resolve(".push");
        Files.createDirectories(pushArea);
        Files.writeString(pushArea.resolve("history.jsonl"), "{}\n");

        DaFileTools.ReadFilePagedTool reader = new DaFileTools.ReadFilePagedTool(sysop, baseRoot);
        ToolOutput read = asToolOutput(reader.invoke(
                Map.of("path", ".push/history.jsonl"), Map.of()));
        assertThat(read.isSuccess()).as("read_file 拒绝保留区").isFalse();

        DaWriteGrepTools.WriteFileTool writer = new DaWriteGrepTools.WriteFileTool(sysop,
                baseRoot.toString());
        ToolOutput write = asToolOutput(writer.invoke(
                Map.of("path", ".push/evil.jsonl", "content", "x"), Map.of()));
        assertThat(write.isSuccess()).as("write_file 拒绝保留区").isFalse();

        DaBuiltinTools.ListFilesTool lister = new DaBuiltinTools.ListFilesTool(sysop, baseRoot);
        ToolOutput listed = asToolOutput(lister.invoke(Map.of("path", ".push"), Map.of()));
        assertThat(listed.isSuccess()).as("list_files 拒绝保留区").isFalse();

        DaWriteGrepTools.GrepTool grep = new DaWriteGrepTools.GrepTool(baseRoot.toString());
        ToolOutput grepped = asToolOutput(grep.invoke(
                Map.of("pattern", "jsonl", "path", ".push"), Map.of()));
        assertThat(grepped.isSuccess()).as("grep 拒绝保留区").isFalse();
    }

    @Test
    void globBaseDefaultsToSessionSegment() throws Exception {
        DaWriteGrepTools.WriteFileTool writer = new DaWriteGrepTools.WriteFileTool(sysop,
                baseRoot.toString());
        writer.invoke(Map.of("path", "findme.md", "content", "x"), Map.of());
        Path other = baseRoot.resolve("other.txt");
        Files.writeString(other, "x");

        DaFileTools.GlobTool glob = new DaFileTools.GlobTool(sysop, baseRoot);
        ToolOutput result = asToolOutput(glob.invoke(Map.of("pattern", "**/*.md"), Map.of()));

        assertThat(((List<?>) ((Map<?, ?>) result.getData()).get("files")))
                .as("glob 缺省基线=会话段，不越出")
                .extracting(file -> String.valueOf(file)).containsExactly("findme.md");
    }
}
