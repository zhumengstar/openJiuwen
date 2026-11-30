/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static com.openjiuwen.da.testsupport.ToolSessions.inSession;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.tools.DaToolCreateTool;
import com.openjiuwen.da.tools.DaWorkspaceRouting;
import com.openjiuwen.da.tools.FakeJiuwenBox;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.harness.security.ShellAst;
import com.openjiuwen.harness.security.ShellAstParseResult;
import com.openjiuwen.harness.security.TieredPolicy;
import com.openjiuwen.harness.security.ToolPermissionHost.PermissionSceneDecision;
import com.openjiuwen.harness.security.ToolPermissionHost.PermissionSceneHookInput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * DaPermissionHost：越界提示、重定向放行判定、注定失败的调用在确认前直接拒绝。路径扫描本身见 core-ext 的
 * ShellCommandPathsTest。
 *
 * @since 0.1.3
 */
class DaPermissionHostTest {
    private static final Map<String, Object> ALL_ALLOW = Map.of("tools", Map.of("bash", "allow"),
            "defaults", Map.of("*", "allow"));

    @Test
    void outsideMessage_windowsSwitchInPosixLine_explainsPosixShell() {
        String message = DaPermissionHost.outsideMessage("dir /b out | find /c \".md\"", "/b");

        assertThat(message).startsWith("[PERMISSION_DENIED] path outside the workspace root is not allowed: /b")
                .contains("POSIX shell");
    }

    @Test
    void outsideMessage_plainPath_noShellHint() {
        assertThat(DaPermissionHost.outsideMessage("type ..\\secret.txt", "..\\secret.txt"))
                .isEqualTo("[PERMISSION_DENIED] path outside the workspace root is not allowed: ..\\secret.txt");
    }

    @Test
    void redirectOnlyEscalation_coreFloorOnAllowedCommand_approved() {
        TieredPolicy.PermissionDecision redirect = TieredPolicy.evaluateTieredPolicy(ALL_ALLOW, "bash",
                Map.of("command", "python run.py > out/log.txt 2>&1"));

        // 与 core 的实际判定对齐：结构兜底把 allow 升为 ask，规则名带 structure_guard 前缀
        assertThat(redirect.permission()).isEqualTo(PermissionLevel.ASK);
        assertThat(redirect.matchedRule()).startsWith(DaPermissionHost.STRUCTURE_GUARD_RULE);
        assertThat(DaPermissionHost.isRedirectOnlyEscalation(redirect, "python run.py > out/log.txt 2>&1")).isTrue();
    }

    @Test
    void editFile_noMatchOrAmbiguous_rejectedBeforeConfirmation(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("t.md"), "风险提醒 风险提醒 来源");

        assertRejected(decide(editInput("Z"), root), "old_string not found in t.md");
        assertRejected(decide(editInput("风险提醒"), root), "appears multiple times (2)");
        assertThat(decide(editInput("来源"), root).map(Object::toString).orElse("")).doesNotContain("old_string");
    }

    // 联网关闭后模型改用 bash 执行 curl
    @Test
    void webOffSession_bashNetworkCommandRejected_webOnLeftToEngine(@TempDir Path root) {
        PermissionSceneHookInput input = input("bash", Map.of("command", "curl -s https://example.com"));

        assertRejected(inSession(new DaToolContext("s1", "t", List.of(), false), () -> decide(input, root)),
                "web access is turned off", "curl");
        assertThat(inSession(new DaToolContext("s1", "t", List.of(), true), () -> decide(input, root))).isEmpty();
    }

    // 推不存在的文件不能先弹确认、允许后才报找不到
    @Test
    void pushFile_missingOrOutside_rejectedBeforeConfirmation(@TempDir Path root) throws IOException {
        Files.createDirectories(root.resolve("output"));
        Files.writeString(root.resolve("output/r.md"), "# r");

        assertRejected(decide(pushFileInput("output/none.pdf"), root), "File not found: output/none.pdf");
        assertRejected(decide(pushFileInput("/etc/passwd"), root), "outside the session workspace");
        assertThat(decide(pushFileInput("output/r.md"), root)).isEmpty();
    }

    // 白名单外的命令不能先弹确认、允许后才报 command not allowed by allowlist
    @Test
    void bash_firstWordOutsideAllowlist_rejectedBeforeConfirmation(@TempDir Path root) {
        List<String> allowlist = List.of("python3", "ls", "cat");

        assertRejected(DaPermissionHost.decide(bashInput("sqlite3 lab.db \"SELECT 1\""), root, allowlist),
                "command not allowed by allowlist: sqlite3", "python3");
        assertRejected(DaPermissionHost.decide(bashInput("  pwsh -Command Get-Date"), root, allowlist));

        // 与 core 同一规则：带路径的白名单命令放行；只看第一个词，管道后面的命令由 core 自己判
        assertThat(DaPermissionHost.decide(bashInput("venv/bin/python3 -V"), root, allowlist)).isEmpty();
        assertThat(DaPermissionHost.decide(bashInput("ls | sqlite3"), root, allowlist)).isEmpty();

        // 空白名单（SANDBOX 模式）不预检
        assertThat(decide(bashInput("sqlite3 lab.db"), root)).isEmpty();
    }

    // 注定建不成的脚本不能先弹确认；预检用已挂载的 tool_create 实例
    @Test
    void toolCreate_scriptThatCannotBeCreated_rejectedBeforeConfirmation(@TempDir Path root) {
        SysOperation sysOperation = new SysOperation(SysOperationCard.builder().id("da-host-tc").name("da-host-tc")
                .mode(OperationMode.LOCAL).workConfig(LocalWorkConfig.builder().workDir(root.toString())
                        .shellAllowlist(List.of("python3", "echo")).build()).build());
        Runner.resourceMgr().removeTool(DaToolCreateTool.ToolCreateTool.TOOL_ID);
        Runner.resourceMgr().addTool(new DaToolCreateTool.ToolCreateTool(sysOperation, root), null);
        try {
            assertRejected(decide(toolCreateInput("chmod +x run.sh && ./run.sh"), root),
                    "command not allowed by allowlist", "the tool was not created");
            assertRejected(decide(toolCreateInput("python3 -c 'print(1)' > /etc/x"), root), "outside the workspace");
            assertThat(decide(toolCreateInput("#!/bin/bash\npython3 -c 'print(1)'"), root)).isEmpty();
        } finally {
            Runner.resourceMgr().removeTool(DaToolCreateTool.ToolCreateTool.TOOL_ID);
        }
    }

    // write_file 写 /etc 不能先弹确认、允许后才报越界
    @Test
    void writeOrEdit_outsideWorkspace_rejectedBeforeConfirmation(@TempDir Path root) {
        assertRejected(decide(input("write_file", Map.of("path", "/etc/da_test.txt", "content", "x")), root),
                "path outside the workspace root");
        assertRejected(decide(input("edit_file", Map.of("path", "../other/t.md", "old_string", "a",
                "new_string", "b")), root));
        assertThat(decide(input("write_file", Map.of("path", "output/r.md", "content", "x")), root)).isEmpty();
    }

    // 只列连接不读写数据，不弹确认；真正的查询仍按 actrule 确认
    @Test
    void dbQuery_listConnectionsApproved_realQueryLeftToEngine(@TempDir Path root) {
        assertApproved(decide(input("db_query", Map.of("connectionId", "list", "sql", "")), root));
        assertThat(decide(input("db_query", Map.of("connectionId", "c-1", "sql", "SELECT 1")), root)).isEmpty();
    }

    // push_content 在 actrule 里是 ask：内容卡片直接放行，type=file 交回引擎按 ask 弹确认（与 push_file 一致）
    @Test
    void pushContent_onlyFileTypeLeftToEngineForConfirmation(@TempDir Path root) {
        assertApproved(decide(pushContentInput("markdown"), root));
        assertApproved(decide(pushContentInput("table"), root));
        assertThat(decide(pushContentInput("file"), root)).isEmpty();
    }

    @Test
    void redirectOnlyEscalation_substitutionOrOtherRule_leftToEngine() {
        String substitution = "echo $(whoami) > out/who.txt";
        TieredPolicy.PermissionDecision withSubstitution = TieredPolicy.evaluateTieredPolicy(ALL_ALLOW, "bash",
                Map.of("command", substitution));
        TieredPolicy.PermissionDecision plainAsk = new TieredPolicy.PermissionDecision(PermissionLevel.ASK,
                "tiered_policy:tools.bash");

        assertThat(DaPermissionHost.isRedirectOnlyEscalation(withSubstitution, substitution)).isFalse();
        assertThat(DaPermissionHost.isRedirectOnlyEscalation(plainAsk, "echo ok > out.txt")).isFalse();
    }

    // 没配沙箱地址：push_file 在确认前就回“未配置”的提示；edit_file 不预检（工具自己会拒绝）
    @Test
    void notConfiguredSandbox_pushFileGetsSetupHint(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("t.md"), "abc");
        SysOperation local = new SysOperation(SysOperationCard.builder().id("perm-local").name("perm-local")
                .mode(OperationMode.LOCAL).build());
        DaWorkspaceRouting routing = DaWorkspaceRouting.bind(local, DaWorkspaceRouting.Mode.NOT_CONFIGURED);

        assertRejected(DaPermissionHost.decide(pushFileInput("t.md"), root, List.of(), routing), "JIUWENBOX_URL");
        assertThat(DaPermissionHost.decide(editInput("Z"), root, List.of(), routing)).isEmpty();
    }

    // 沙箱态：文件在沙箱里；本地有的（尚未同步的对话附件等）也算存在；edit_file 按沙箱里的内容预检
    @Test
    void sandbox_prechecksLookInsideTheSandbox(@TempDir Path root) throws Exception {
        try (FakeJiuwenBox box = new FakeJiuwenBox()) {
            DaWorkspaceRouting routing = DaWorkspaceRouting.of(box.channel(root));
            box.put(root.resolve("t.md"), "only in sandbox");
            Files.writeString(root.resolve("local.csv"), "a,b");

            assertThat(DaPermissionHost.decide(pushFileInput("t.md"), root, List.of(), routing)).isEmpty();
            assertThat(DaPermissionHost.decide(pushFileInput("local.csv"), root, List.of(), routing)).isEmpty();
            assertRejected(DaPermissionHost.decide(pushFileInput("none.md"), root, List.of(), routing),
                    "File not found: none.md");
            Files.writeString(root.resolve("t.md"), "stale local copy");
            assertThat(DaPermissionHost.decide(input("edit_file", Map.of("path", "t.md", "old_string", "only",
                    "new_string", "x")), root, List.of(), routing)).isEmpty();
            assertRejected(DaPermissionHost.decide(input("edit_file", Map.of("path", "t.md", "old_string", "stale",
                    "new_string", "x")), root, List.of(), routing), "old_string not found");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ls", "cat file", "head file", "grep pattern file", "wc file"})
    void bashAsk_simpleReadOnlyCommand_approved(String command, @TempDir Path root) {
        assertApproved(decide(engineInput("bash", Map.of("command", command), root, "ask"), root));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "cat file > out", "cat file < input", "ls | cat", "ls && cat file", "cat $(whoami)",
            "grep `whoami` file", "cat <<EOF\ncontent\nEOF", "cat ${HOME}/file", "cat $HOME/file",
            "cat <(ls)", "cat 'unterminated", "touch file"
    })
    void bashAsk_unsafeOrWriteCommand_leftToEngine(String command, @TempDir Path root) {
        assertThat(decide(engineInput("bash", Map.of("command", command), root, "ask"), root)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "cat file & touch out", "cat file&touch out", "cat file &touch out", "cat file& touch out",
            "cat file&"
    })
    void bashAsk_backgroundCommand_leftToEngine(String command, @TempDir Path root) {
        assertThat(decide(engineInput("bash", Map.of("command", command), root, "ask"), root)).isEmpty();
    }

    @Test
    void bashAsk_adjacentBackground_parserMissDoesNotApprove(@TempDir Path root) {
        String command = "cat file&touch out";
        ShellAstParseResult parsed = ShellAst.parseShellForPermission(command);

        assertThat(parsed.getKind()).isEqualTo("simple");
        assertThat(parsed.getFlags().hasActualOperatorNodes()).isFalse();
        assertThat(parsed.getSubcommands().get(0).getArgv()).containsExactly("cat", "file&touch", "out");
        assertThat(decide(engineInput("bash", Map.of("command", command), root, "ask"), root)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"cat 'file&touch' out", "cat \"file&touch\" out", "cat file\\&touch out"})
    void bashAsk_quotedOrEscapedAmpersand_approved(String command, @TempDir Path root) {
        assertApproved(decide(engineInput("bash", Map.of("command", command), root, "ask"), root));
    }

    @Test
    void bashAsk_denyAndPrechecks_preserved(@TempDir Path root) {
        PermissionSceneHookInput denied = engineInput("bash", Map.of("command", "ls"), root, "deny");
        PermissionSceneHookInput outsideAllowlist = engineInput("bash", Map.of("command", "ls"), root, "ask");
        PermissionSceneHookInput outsideWorkspace = engineInput(
                "bash", Map.of("command", "cat /etc/passwd"), root, "ask");

        assertThat(decide(denied, root)).isEmpty();
        assertRejected(DaPermissionHost.decide(outsideAllowlist, root, List.of("cat")),
                "command not allowed by allowlist: ls");
        assertRejected(decide(outsideWorkspace, root), "path outside the workspace root");
    }

    @Test
    void writeTools_askDecision_leftToEngine(@TempDir Path root) {
        PermissionSceneHookInput write = engineInput("write_file",
                Map.of("path", "output.txt", "content", "new"), root, "ask");
        PermissionSceneHookInput edit = engineInput("edit_file",
                Map.of("path", "output.txt", "old_string", "old", "new_string", "new"), root, "ask");

        assertThat(decide(write, root)).isEmpty();
        assertThat(decide(edit, root)).isEmpty();
    }

    private static Optional<PermissionSceneDecision> decide(PermissionSceneHookInput input, Path root) {
        return DaPermissionHost.decide(input, root, List.of());
    }

    // 确认前直接拒绝，裁定里带着这些文字
    private static void assertRejected(Optional<PermissionSceneDecision> decision, String... fragments) {
        assertThat(decision).hasValueSatisfying(value -> {
            assertThat(value.action()).isEqualTo("reject");
            assertThat(List.of(fragments)).allSatisfy(fragment -> assertThat(value.toString()).contains(fragment));
        });
    }

    private static void assertApproved(Optional<PermissionSceneDecision> decision) {
        assertThat(decision).hasValueSatisfying(value -> assertThat(value.action()).isEqualTo("approve"));
    }

    private static PermissionSceneHookInput input(String tool, Map<String, Object> args) {
        return new PermissionSceneHookInput(null, null, null, tool, args, null);
    }

    private static PermissionSceneHookInput editInput(String old) {
        return input("edit_file", Map.of("path", "t.md", "old_string", old, "new_string", "x"));
    }

    private static PermissionSceneHookInput pushFileInput(String filePath) {
        return input("push_file", Map.of("filePath", filePath, "title", "t"));
    }

    private static PermissionSceneHookInput engineInput(String tool, Map<String, Object> args, Path root,
            String permission) {
        Map<String, Object> config = Map.of("tools", Map.of(tool, permission), "defaults", Map.of("*", "ask"));
        PermissionEngine engine = new PermissionEngine(config, null, null, root);
        return new PermissionSceneHookInput(null, null, null, tool, args, engine);
    }

    private static PermissionSceneHookInput bashInput(String command) {
        return input("bash", Map.of("command", command));
    }

    private static PermissionSceneHookInput toolCreateInput(String script) {
        return input("tool_create", Map.of("name", "t", "description", "d", "script", script));
    }

    private static PermissionSceneHookInput pushContentInput(String type) {
        return input("push_content", Map.of("type", type, "title", "报告", "filePath", "output/r.md"));
    }
}
