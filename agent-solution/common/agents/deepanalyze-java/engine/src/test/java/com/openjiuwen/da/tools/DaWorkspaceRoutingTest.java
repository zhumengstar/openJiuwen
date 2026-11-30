/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.da.push.DaSessionOutputChannel;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.da.tools.env.PushContentRequest;
import com.openjiuwen.da.tools.env.PushFileRequest;
import com.openjiuwen.da.tools.env.PushResult;
import com.openjiuwen.da.tools.file.DaFileTools;
import com.openjiuwen.da.tools.file.DaWriteGrepTools;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 文件与命令类工具的三种执行去处：开关关闭走本地；开关打开没配地址一律不执行；开关打开配了地址全部经沙箱，
 * 会话文件只有沙箱里一份（本地输入同步进沙箱、推送从沙箱取）。沙箱态用 {@link FakeJiuwenBox} 应答，
 * 它的文件与本地文件系统分开，能查出哪个工具读写错了地方。
 */
class DaWorkspaceRoutingTest {
    private static final String TEMPLATE = "/api/sessions/{sessionId}/output/{fileName}";

    @TempDir
    Path base;

    private Path sessionRoot;

    @BeforeEach
    void setUp() {
        DaToolContextHolder.set(new DaToolContext("s1", "default-user", List.of()));
        sessionRoot = DaSessionWorkspace.effectiveRoot(base);
    }

    @AfterEach
    void tearDown() {
        DaToolContextHolder.clear();
    }

    @Test
    void modeFollowsSwitchThenUrl() {
        assertThat(DaWorkspaceRouting.resolve(false, null)).isEqualTo(DaWorkspaceRouting.Mode.LOCAL);
        assertThat(DaWorkspaceRouting.resolve(false, "http://box:8321")).isEqualTo(DaWorkspaceRouting.Mode.LOCAL);
        assertThat(DaWorkspaceRouting.resolve(true, null)).isEqualTo(DaWorkspaceRouting.Mode.NOT_CONFIGURED);
        assertThat(DaWorkspaceRouting.resolve(true, "  ")).isEqualTo(DaWorkspaceRouting.Mode.NOT_CONFIGURED);
        assertThat(DaWorkspaceRouting.resolve(true, "http://box:8321")).isEqualTo(DaWorkspaceRouting.Mode.SANDBOX);
    }

    @Test
    void unboundChannelFollowsItsCardMode() {
        assertThat(DaWorkspaceRouting.of(null).mode()).isEqualTo(DaWorkspaceRouting.Mode.LOCAL);
        assertThat(DaWorkspaceRouting.of(local()).mode()).isEqualTo(DaWorkspaceRouting.Mode.LOCAL);
        assertThat(DaWorkspaceRouting.of(local()).prepare(sessionRoot)).isEmpty();
        assertThat(DaWorkspaceRouting.of(sandbox("http://127.0.0.1:1")).mode())
                .isEqualTo(DaWorkspaceRouting.Mode.SANDBOX);
    }

    @Test
    void notConfiguredRefusesEveryWorkspaceToolAndTouchesNothing() throws Exception {
        SysOperation channel = local();
        DaWorkspaceRouting.bind(channel, DaWorkspaceRouting.Mode.NOT_CONFIGURED);
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("a.md"), "existing", StandardCharsets.UTF_8);
        List<ToolOutput> outputs = List.of(
                call(new DaWriteGrepTools.WriteFileTool(channel, base.toString()), Map.of("path", "b.md",
                        "content", "x")),
                call(new DaFileTools.ReadFilePagedTool(channel, base), Map.of("path", "a.md")),
                call(new DaFileTools.EditFileTool(channel, base), Map.of("path", "a.md", "old_string", "existing",
                        "new_string", "changed")),
                call(new DaBuiltinTools.ListFilesTool(channel, base), Map.of()),
                call(new DaFileTools.GlobTool(channel, base), Map.of("pattern", "*.md")),
                call(new DaWriteGrepTools.NotebookReadTool(channel, base), Map.of("path", "n.ipynb")),
                call(new DaWriteGrepTools.GrepTool(base.toString(), channel), Map.of("pattern", "x")),
                call(new DaBuiltinTools.BashCommandTool(channel, base.toString()), Map.of("command", "echo hi")),
                call(new DaToolCreateTool.ToolCreateTool(channel, base), Map.of("name", "my_tool",
                        "description", "demo", "script", "echo {}")));
        for (ToolOutput output : outputs) {
            assertThat(output.isSuccess()).isFalse();
            assertThat(output.getError()).contains("JIUWENBOX_URL");
        }
        assertThat(sessionRoot.resolve("b.md")).doesNotExist();
        assertThat(Files.readString(sessionRoot.resolve("a.md"), StandardCharsets.UTF_8)).isEqualTo("existing");

        DaSessionOutputChannel push = new DaSessionOutputChannel(base, TEMPLATE, 1_000_000L, channel);
        assertThat(error(push.pushFile(new PushFileRequest("a.md", "A", null, false)))).contains("JIUWENBOX_URL");
        assertThat(error(push.pushContent(new PushContentRequest("markdown", "A", null, "a.md", null, false))))
                .contains("JIUWENBOX_URL");
        PushResult inline = push.pushContent(new PushContentRequest("markdown", "Inline", "# hi", null, null, false));
        assertThat(inline.fields()).containsEntry("pushed", true);
    }

    @Test
    void sandboxToolsShareOneCopyInTheSandbox() throws Exception {
        try (FakeJiuwenBox box = new FakeJiuwenBox()) {
            SysOperation channel = sandbox(box.url());
            Path note = sessionRoot.resolve("notes").resolve("a.md");

            ToolOutput written = call(new DaWriteGrepTools.WriteFileTool(channel, base.toString()),
                    Map.of("path", "notes/a.md", "content", "hello sandbox\nsecond line"));
            assertThat(written.isSuccess()).as(String.valueOf(written.getError())).isTrue();
            assertThat(box.text(note)).contains("hello sandbox\nsecond line");
            assertThat(note).doesNotExist();

            ToolOutput read = call(new DaFileTools.ReadFilePagedTool(channel, base), Map.of("path", "notes/a.md"));
            assertThat(String.valueOf(read.getData())).contains("hello sandbox");

            ToolOutput grep = call(new DaWriteGrepTools.GrepTool(base.toString(), channel),
                    Map.of("pattern", "sandbox"));
            assertThat(grep.isSuccess()).as(String.valueOf(grep.getError())).isTrue();
            assertThat(String.valueOf(grep.getData())).contains("notes/a.md").contains("hello sandbox");

            ToolOutput listed = call(new DaBuiltinTools.ListFilesTool(channel, base), Map.of("path", "notes"));
            assertThat(listed.isSuccess()).as(String.valueOf(listed.getError())).isTrue();
            assertThat(String.valueOf(listed.getData())).contains("notes/a.md");

            ToolOutput globbed = call(new DaFileTools.GlobTool(channel, base), Map.of("pattern", "**/*.md"));
            assertThat(String.valueOf(globbed.getData())).contains("notes/a.md");

            ToolOutput edited = call(new DaFileTools.EditFileTool(channel, base), Map.of("path", "notes/a.md",
                    "old_string", "second", "new_string", "2nd"));
            assertThat(edited.isSuccess()).as(String.valueOf(edited.getError())).isTrue();
            assertThat(box.text(note)).contains("hello sandbox\n2nd line");

            ToolOutput bash = call(new DaBuiltinTools.BashCommandTool(channel, base.toString()),
                    Map.of("command", "cat 'notes/a.md'"));
            assertThat(String.valueOf(bash.getData())).contains("2nd line");

            DaSessionOutputChannel push = new DaSessionOutputChannel(base, TEMPLATE, 1_000_000L, channel);
            PushResult pushed = push.pushFile(new PushFileRequest("notes/a.md", "A", null, false));
            assertThat(pushed.fields()).containsEntry("pushed", true);
            Path staged = sessionRoot.resolve("output").resolve(String.valueOf(pushed.fields().get("fileName")));
            assertThat(Files.readString(staged, StandardCharsets.UTF_8)).isEqualTo("hello sandbox\n2nd line");
            PushResult card = push.pushContent(new PushContentRequest("markdown", "A", null, "notes/a.md", null,
                    true));
            assertThat(String.valueOf(card.fields().get("data"))).isEqualTo("hello sandbox\n2nd line");

            // 暂存的下载副本随下一次工具调用同步进沙箱：沙箱里看到的目录与本地态一致
            call(new DaBuiltinTools.ListFilesTool(channel, base), Map.of());
            assertThat(box.text(staged)).contains("hello sandbox\n2nd line");
        }
    }

    @Test
    void sandboxSeesFilesCreatedOnlyInsideIt() throws Exception {
        try (FakeJiuwenBox box = new FakeJiuwenBox()) {
            SysOperation channel = sandbox(box.url());
            call(new DaBuiltinTools.ListFilesTool(channel, base), Map.of());
            ToolOutput made = call(new DaBuiltinTools.BashCommandTool(channel, base.toString()),
                    Map.of("command", "printf '%s' 'from a command' > 'reports/r.txt'"));
            assertThat(made.isSuccess()).as(String.valueOf(made.getError())).isTrue();
            assertThat(sessionRoot.resolve("reports")).doesNotExist();

            ToolOutput listed = call(new DaBuiltinTools.ListFilesTool(channel, base), Map.of("path", "reports"));
            assertThat(listed.isSuccess()).as(String.valueOf(listed.getError())).isTrue();
            assertThat(String.valueOf(listed.getData())).contains("reports/r.txt");
            ToolOutput globbed = call(new DaFileTools.GlobTool(channel, base),
                    Map.of("pattern", "*.txt", "path", "reports"));
            assertThat(String.valueOf(globbed.getData())).contains("reports/r.txt");
            ToolOutput grep = call(new DaWriteGrepTools.GrepTool(base.toString(), channel),
                    Map.of("pattern", "command", "path", "reports"));
            assertThat(String.valueOf(grep.getData())).contains("reports/r.txt");
            PushResult pushed = new DaSessionOutputChannel(base, TEMPLATE, 1_000_000L, channel)
                    .pushFile(new PushFileRequest("reports/r.txt", "R", null, false));
            assertThat(pushed.fields()).containsEntry("pushed", true);
        }
    }

    @Test
    void localInputsReachTheSandboxOnceAndSandboxEditsStay() throws Exception {
        try (FakeJiuwenBox box = new FakeJiuwenBox()) {
            Path attachment = sessionRoot.resolve("media").resolve("m1").resolve("data.txt");
            Files.createDirectories(attachment.getParent());
            Files.writeString(attachment, "attachment body", StandardCharsets.UTF_8);
            SysOperation channel = sandbox(box.url());

            ToolOutput read = call(new DaFileTools.ReadFilePagedTool(channel, base),
                    Map.of("path", "media/m1/data.txt"));
            assertThat(String.valueOf(read.getData())).contains("attachment body");
            box.put(attachment, "edited in sandbox");
            call(new DaBuiltinTools.ListFilesTool(channel, base), Map.of());
            assertThat(box.text(attachment)).contains("edited in sandbox");
            assertThat(box.uploads.get(key(attachment)).get()).isEqualTo(1);

            // 换一个通道实例（相当于引擎重启）：同步记录在会话目录里，本地没变就不重传
            SysOperation restarted = sandbox(box.url());
            call(new DaBuiltinTools.ListFilesTool(restarted, base), Map.of());
            assertThat(box.uploads.get(key(attachment)).get()).isEqualTo(1);
            assertThat(box.text(attachment)).contains("edited in sandbox");

            Files.writeString(attachment, "replaced locally, longer", StandardCharsets.UTF_8);
            call(new DaBuiltinTools.ListFilesTool(restarted, base), Map.of());
            assertThat(box.uploads.get(key(attachment)).get()).isEqualTo(2);
            assertThat(box.text(attachment)).contains("replaced locally, longer");
        }
    }

    @Test
    void syncRecordsAreSharedAcrossChannelInstances() throws Exception {
        try (FakeJiuwenBox box = new FakeJiuwenBox()) {
            Path first = sessionRoot.resolve("media").resolve("m1").resolve("a.txt");
            Path second = sessionRoot.resolve("media").resolve("m2").resolve("b.txt");
            Files.createDirectories(first.getParent());
            Files.writeString(first, "first", StandardCharsets.UTF_8);
            SysOperation channelA = sandbox(box.url());
            SysOperation channelB = sandbox(box.url());
            call(new DaBuiltinTools.ListFilesTool(channelA, base), Map.of());

            // 另一个通道实例同步了新附件、沙箱里随后改了它；原来那个实例再同步时不能拿旧记录把它盖回去
            Files.createDirectories(second.getParent());
            Files.writeString(second, "second", StandardCharsets.UTF_8);
            call(new DaBuiltinTools.ListFilesTool(channelB, base), Map.of());
            box.put(second, "edited in sandbox");
            call(new DaBuiltinTools.ListFilesTool(channelA, base), Map.of());

            assertThat(box.uploads.get(key(first)).get()).isEqualTo(1);
            assertThat(box.uploads.get(key(second)).get()).isEqualTo(1);
            assertThat(box.text(second)).contains("edited in sandbox");
        }
    }

    @Test
    void oversizedSandboxFilesAreNotDownloaded() throws Exception {
        try (FakeJiuwenBox box = new FakeJiuwenBox()) {
            SysOperation channel = sandbox(box.url());
            call(new DaBuiltinTools.ListFilesTool(channel, base), Map.of());
            Path big = sessionRoot.resolve("big.log");
            box.put(big, "x".repeat(2 * 1024 * 1024));

            ToolOutput grep = call(new DaWriteGrepTools.GrepTool(base.toString(), channel),
                    Map.of("pattern", "x", "path", "big.log"));
            assertThat(grep.isSuccess()).as(String.valueOf(grep.getError())).isTrue();
            assertThat(String.valueOf(grep.getData())).contains("largerThan1MB=1");

            DaSessionOutputChannel push = new DaSessionOutputChannel(base, TEMPLATE, 1_000_000L, channel);
            assertThat(error(push.pushFile(new PushFileRequest("big.log", "Big", null, false))))
                    .contains("push size limit");
            assertThat(error(push.pushContent(new PushContentRequest("markdown", "Big", null, "big.log", null,
                    false)))).contains("push size limit");
            assertThat(box.downloadCount(big)).isZero();
            assertThat(error(push.pushFile(new PushFileRequest("absent.log", "None", null, false))))
                    .contains("File not found");
        }
    }

    @Test
    void transientFilesGoWhereScriptsRun() throws Exception {
        try (FakeJiuwenBox box = new FakeJiuwenBox()) {
            DaWorkspaceRouting routing = DaWorkspaceRouting.of(sandbox(box.url()));
            Path input = base.resolve(".da-tools").resolve("s1").resolve("t-input.json");
            routing.writeTransient(input, "{\"a\":1}");
            assertThat(box.text(input)).contains("{\"a\":1}");
            assertThat(input).doesNotExist();
            routing.deleteTransient(input);
            assertThat(box.text(input)).isEmpty();
        }
    }

    private SysOperation local() {
        return new SysOperation(SysOperationCard.builder().id("da-routing-local").name("da-routing-local")
                .mode(OperationMode.LOCAL)
                .workConfig(LocalWorkConfig.builder().workDir(base.toString()).build())
                .build());
    }

    private SysOperation sandbox(final String url) {
        // core 按隔离键缓存沙箱端点：每个用例用自己的前缀，免得拿到上一个用例（已关掉的）测试服务的地址
        SandboxGatewayConfig gateway = SandboxGatewayConfig.builder().gatewayUrl(url)
                .isolation(SandboxIsolationConfig.builder().prefix("da-routing-" + java.util.UUID.randomUUID())
                        .containerScope(ContainerScope.SESSION).build())
                .launcherConfig(SandboxLauncherConfig.builder().launcherType("pre_deploy")
                        .sandboxType("jiuwenbox").baseUrl(url).build())
                .build();
        return new SysOperation(SysOperationCard.builder().id("da-routing-sandbox").name("da-routing-sandbox")
                .mode(OperationMode.SANDBOX)
                .workConfig(LocalWorkConfig.builder().workDir(base.toString()).build())
                .gatewayConfig(gateway).build());
    }

    private static ToolOutput call(final com.openjiuwen.core.foundation.tool.Tool tool,
            final Map<String, Object> args) throws Exception {
        Object raw = tool.invoke(args, Map.of());
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw);
    }

    private static String error(final PushResult result) {
        return String.valueOf(result.fields().get("error"));
    }

    private static String key(final Path path) {
        return path.toString().replace('\\', '/');
    }
}
