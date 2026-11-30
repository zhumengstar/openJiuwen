/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 通道①增强包装族行为测试——bash（超时钳制/非法拒绝/真执行）/ list_files
 * （递归/目录标记/截断）/ sleep（钳制与带内报告）。
 */
class DaBuiltinToolsTest {
    @TempDir
    Path tempDir;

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
     * 取键值为列表（先检查实际类型）。
     *
     * @param data data Map
     * @param key 键名
     * @return 列表（类型不符抛 AssertionError）
     */
    private static List<?> dataList(final Map<?, ?> data, final String key) {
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

    /**
     * 测试用 LOCAL 模式 sysop 通道（真实子进程经 core LocalShellOperation）。
     *
     * @return LOCAL 模式通道
     */
    private static SysOperation localSysop() {
        // 白名单与生产装配一致（DaEngineConfiguration 传入 DA 的命令白名单；core 缺省表不含 cmdlet）
        return new SysOperation(SysOperationCard.builder().id("da-bash-test").name("da-bash-test")
                .mode(OperationMode.LOCAL)
                .workConfig(LocalWorkConfig.builder().workDir(System.getProperty("user.dir"))
                        .shellAllowlist(
                                new com.openjiuwen.da.config.DaProperties().getEmbeddedTools().getShellAllowlist())
                        .build())
                .build());
    }

    /**
     * 测试用 LOCAL 模式 sysop 通道（工作目录锚定 @TempDir——枚举面专用）。
     *
     * @param dir 工作目录
     * @return LOCAL 模式通道
     */
    private static SysOperation localSysop(final java.nio.file.Path dir) {
        return new SysOperation(SysOperationCard.builder().id("da-list-test").name("da-list-test")
                .mode(OperationMode.LOCAL)
                .workConfig(LocalWorkConfig.builder().workDir(dir.toString()).build())
                .build());
    }

    @Test
    void bashRunsEchoThroughSysopChannel() {
        DaBuiltinTools.BashCommandTool tool = new DaBuiltinTools.BashCommandTool(localSysop(), tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of("command", "echo da-bash-ok"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(String.valueOf(result.getData())).contains("da-bash-ok");
    }

    @Test
    void bashRejectsInvalidTimeout() {
        DaBuiltinTools.BashCommandTool tool = new DaBuiltinTools.BashCommandTool(localSysop(), tempDir.toString());

        ToolOutput result = asToolOutput(
                tool.invoke(Map.of("command", "echo x", "timeout", 0), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("positive");
    }

    @Test
    void bashTimeoutKillsLongCommandThroughChannel() {
        DaBuiltinTools.BashCommandTool tool = new DaBuiltinTools.BashCommandTool(localSysop(), tempDir.toString());

        ToolOutput result = asToolOutput(
                tool.invoke(Map.of("command", "sleep 5", "timeout", 1), Map.of()));

        assertThat(result.isSuccess()).as("通道超时应终止长命令（timeout 真传导）").isFalse();
    }

    @Test
    void bashChannelCarriesExitCodeAndStreams() {
        DaBuiltinTools.BashCommandTool tool = new DaBuiltinTools.BashCommandTool(localSysop(), tempDir.toString());

        ToolOutput ok = asToolOutput(tool.invoke(Map.of("command", "echo ch-ok"), Map.of()));
        ToolOutput fail = asToolOutput(tool.invoke(Map.of("command", "exit 7"), Map.of()));

        assertThat(ok.isSuccess()).isTrue();
        assertThat(String.valueOf(dataMap(ok).get("stdout"))).contains("ch-ok");
        assertThat(fail.isSuccess()).as("非零退出码=失败信封").isFalse();
        assertThat(String.valueOf(fail.getError()) + dataMap(fail)).contains("7");
    }

    @Test
    void bashRequiresCommand() {
        DaBuiltinTools.BashCommandTool tool = new DaBuiltinTools.BashCommandTool(localSysop(), tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("required");
    }

    @Test
    void listFilesNonRecursiveMarksDirectories() throws Exception {
        Files.createDirectories(tempDir.resolve("sub"));
        Files.writeString(tempDir.resolve("a.txt"), "x");
        DaBuiltinTools.ListFilesTool tool = new DaBuiltinTools.ListFilesTool(localSysop(tempDir), tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        List<?> files = dataListKey(dataMap(result), "files");
        assertThat(files).as("目录带 / 后缀与文件一起返回，按路径字母序").hasSize(2);
        assertThat(files.get(0)).isEqualTo("a.txt");
        assertThat(files.get(1)).isEqualTo("sub/");
    }

    @Test
    void listFilesRecursiveCountsAllAndReportsTruncation() throws Exception {
        Files.createDirectories(tempDir.resolve("d1/d2"));
        Files.writeString(tempDir.resolve("d1/f.txt"), "x");
        Files.writeString(tempDir.resolve("d1/d2/g.txt"), "x");
        DaBuiltinTools.ListFilesTool tool = new DaBuiltinTools.ListFilesTool(localSysop(tempDir), tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("recursive", true), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("total")).as("两个目录 + 两个文件").isEqualTo(4L);
        List<?> entries = dataList(data, "files");
        assertThat(entries).hasSize(4);
        assertThat(entries.stream().map(String::valueOf).toList())
                .containsExactly("d1/", "d1/d2/", "d1/d2/g.txt", "d1/f.txt");
    }

    @Test
    void listFilesNonRecursiveAlsoCapsAtLimit() throws Exception {
        for (int i = 0; i < 505; i++) {
            Files.writeString(tempDir.resolve("f" + String.format("%03d", i) + ".txt"), "x");
        }
        DaBuiltinTools.ListFilesTool tool = new DaBuiltinTools.ListFilesTool(localSysop(tempDir), tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("total")).isEqualTo(505L);
        assertThat(dataList(data, "files")).hasSize(500);
        assertThat(dataBool(data, "truncated")).as("非递归同样有界＋声明截断（族律）").isTrue();
    }

    @Test
    void listFilesRejectsOutsideRoot() {
        DaBuiltinTools.ListFilesTool tool = new DaBuiltinTools.ListFilesTool(localSysop(tempDir), tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("path", "../outside"), Map.of()));
        ToolOutput missing = asToolOutput(tool.invoke(Map.of("path", "no-such-dir"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("outside the workspace root");
        assertThat(missing.getError()).as("不存在与越界分开报").isEqualTo("directory not found: no-such-dir");
    }

    @Test
    void listFilesWorkspaceRootNotCreatedYetListsEmpty() {
        Path root = tempDir.resolve("session-not-created");
        DaBuiltinTools.ListFilesTool tool = new DaBuiltinTools.ListFilesTool(localSysop(tempDir), root);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).as("工作区还没建时按空目录列出").isTrue();
        assertThat(dataList(dataMap(result), "files")).isEmpty();
    }

    @Test
    void sleepClampsDurationAndReportsInBand() {
        DaBuiltinTools.SleepTool tool = new DaBuiltinTools.SleepTool();

        ToolOutput result = asToolOutput(
                tool.invoke(Map.of("duration", 0, "reason", "poll"), Map.of()));

        assertThat(result.isSuccess()).as("0 钳到下限 1s").isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("slept")).isEqualTo(1);
        assertThat(String.valueOf(data.get("reason"))).isEqualTo("poll");
    }

    @Test
    void sleepRequiresDuration() {
        DaBuiltinTools.SleepTool tool = new DaBuiltinTools.SleepTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("required");
    }

    @Test
    void powershellRequiresCommand() {
        DaBuiltinTools.PowerShellCommandTool tool =
                new DaBuiltinTools.PowerShellCommandTool(localSysop(), tempDir.toString());

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat(result.isSuccess()).as("空命令拒绝（不触执行）").isFalse();
        assertThat(result.getError()).contains("command is required");
    }

    @Test
    void powershellRejectsInvalidTimeout() {
        DaBuiltinTools.PowerShellCommandTool tool =
                new DaBuiltinTools.PowerShellCommandTool(localSysop(), tempDir.toString());

        ToolOutput result = asToolOutput(
                tool.invoke(Map.of("command", "echo x", "timeout", 0), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("positive");
    }

    @Test
    void powershellRoutesThroughChannelOnWindowsHosts() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase()
                .contains("win"), "powershell 执行面仅 Windows 宿主验证");
        DaBuiltinTools.PowerShellCommandTool tool =
                new DaBuiltinTools.PowerShellCommandTool(localSysop(), tempDir.toString());

        ToolOutput result = asToolOutput(
                tool.invoke(Map.of("command", "Write-Output ps-ok"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(String.valueOf(dataMap(result).get("stdout"))).contains("ps-ok");
    }

    @Test
    void shellOutputCappedKeepingHeadAndTail() {
        String big = "H".repeat(25_000) + "M".repeat(20_000) + "T".repeat(5_000);

        String capped = DaBuiltinTools.BashCommandTool.capOutput(big);

        assertThat(capped.length()).isLessThan(31_000);
        assertThat(capped).startsWith("HHHH").endsWith("TTTT").contains("chars omitted");
        assertThat(DaBuiltinTools.BashCommandTool.capOutput("short")).isEqualTo("short");
    }
}
