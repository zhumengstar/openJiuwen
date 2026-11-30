/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static com.openjiuwen.da.testsupport.RailContexts.withContext;
import static com.openjiuwen.da.testsupport.ToolResults.data;
import static com.openjiuwen.da.testsupport.ToolResults.output;
import static com.openjiuwen.da.testsupport.ToolSessions.inSession;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.sysop.BaseShellOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextRail;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * tool_create 行为测试——创建面（白名单/查重/上限）与执行面（脚本→通道→
 * JSON 解析/原始文本回退）。
 */
class DaToolCreateToolTest {
    private static final String ECHO_INPUT = "cat \"$" + DaToolCreateTool.INPUT_ENV + "\"";

    @TempDir
    Path tempDir;

    /**
     * 清空进程内动态工具登记（REGISTRY 为进程生命周期——不清空会把夹具名
     * 泄漏进同 JVM 后续装配面测试的工具清单，如 parity golden 比对）。
     */
    @AfterEach
    void clearDynamicToolRegistry() {
        DaToolCreateTool.resetRegisteredForTest();
    }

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

    private static ToolOutput dataMap(final ToolOutput result) {
        if (result.getData() instanceof Map<?, ?> map) {
            return result;
        }
        throw new AssertionError("expected map data");
    }

    private SysOperation sysop() {
        return new SysOperation(SysOperationCard.builder().id("da-tc-test").name("da-tc-test")
                .mode(OperationMode.LOCAL)
                .workConfig(LocalWorkConfig.builder().workDir(tempDir.toString()).build())
                .build());
    }

    @Test
    void createWritesScriptAndReportsSuccess() {
        DaToolCreateTool.ToolCreateTool tool = new DaToolCreateTool.ToolCreateTool(sysop(), tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "name", "echo_test",
                "description", "Echo the input",
                "script", "echo '{\"ok\": true}'"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(dataMap(result).getData()).isNotNull();
        assertThat(java.nio.file.Files.exists(tempDir.resolve(".da-tools/echo_test.sh"))).isTrue();
    }

    // 建的工具归本会话、落盘（不能让别的会话看到、调用，也不能只在内存里、重启即消失）
    @Test
    void createdToolBelongsToItsSessionAndIsPersisted() throws Exception {
        assertThat(create("sess-a", "sess_scoped_tool", "x", "echo '{}'").isSuccess()).isTrue();
        assertThat(DaToolCreateTool.foreignTools("sess-b")).contains("sess_scoped_tool");
        assertThat(DaToolCreateTool.foreignTools("sess-a")).doesNotContain("sess_scoped_tool");
        assertThat(Files.readString(tempDir.resolve(".da-tools/sess-a/sess_scoped_tool.json")))
                .contains("\"owner\":\"sess-a\"");
    }

    // 别的会话建过的名字，本会话照样能建、能用
    @Test
    void sameNameInDifferentSessionsIsIndependent() {
        LocalFunction dynamic = dynamic("same_name_tool");
        assertThat(create("sess-a", "same_name_tool", "from a", "echo '{\"who\": \"alpha\"}'").isSuccess()).isTrue();
        ToolOutput createdInB = create("sess-b", "same_name_tool", "from b", "echo '{\"who\": \"bravo1\"}'");
        assertThat(createdInB.isSuccess()).as("error=" + createdInB.getError()).isTrue();
        assertThat(data(createdInB).get("replaced")).as("别的会话的同名工具不算本会话的旧版本").isEqualTo(false);
        ToolOutput replacedInB = create("sess-b", "same_name_tool", "from b", "echo '{\"who\": \"bravo\"}'");
        assertThat(data(replacedInB).get("replaced")).as("同会话同名再建即替换").isEqualTo(true);

        // 断言只看标记词：Windows 上 echo 走 cmd，单引号会原样输出（落到 raw_output）
        assertThat(outputIn("sess-a", dynamic, Map.of())).contains("alpha").doesNotContain("bravo");
        assertThat(outputIn("sess-b", dynamic, Map.of())).contains("bravo").doesNotContain("bravo1")
                .doesNotContain("alpha");
        ToolOutput fromC = inSession("sess-c", () -> call(dynamic, Map.of()));
        assertThat(fromC.isSuccess()).isFalse();
        assertThat(fromC.getError()).contains("created in another session");
        assertThat(DaToolCreateTool.foreignTools("sess-c")).contains("same_name_tool");
        assertThat(DaToolCreateTool.foreignTools("sess-b")).doesNotContain("same_name_tool");
    }

    @Test
    void sessionViewShowsTheSessionsOwnDefinition() {
        create("sess-a", Map.of("name", "viewed_tool", "description", "from a", "script", "echo '{}'",
                "inputSchema", Map.of("properties", Map.of("q", Map.of("type", "string")))));
        create("sess-b", "viewed_tool", "from b", "echo '{}'");
        ToolInfo listed = info("viewed_tool", "from b (dynamic tool)");

        assertThat(DaToolCreateTool.sessionView(listed, "sess-a").getDescription()).startsWith("from a");
        assertThat(DaToolCreateTool.sessionView(listed, "sess-a").getParameters()).containsKey("properties");
        assertThat(DaToolCreateTool.sessionView(listed, "sess-b").getDescription()).startsWith("from b");
        ToolInfo other = info("read_file", "r");
        assertThat(DaToolCreateTool.sessionView(other, "sess-a")).isSameAs(other);
    }

    @Test
    void persistedToolsAreRestoredPerSessionAfterRestart() throws Exception {
        create("sess-a", "kept_tool", "a", "echo '{\"who\": \"alpha\"}'");
        create("sess-b", "kept_tool", "b", "echo '{\"who\": \"bravo\"}'");

        // 直接落在 .da-tools/ 下的定义也读回，归属按文件里的 owner
        Files.writeString(tempDir.resolve(".da-tools/legacy_tool.sh"), "echo '{\"who\": \"oldone\"}'");
        Files.writeString(tempDir.resolve(".da-tools/legacy_tool.json"),
                "{\"description\":\"old\",\"inputSchema\":{},\"owner\":\"sess-a\"}");
        DaToolCreateTool.resetRegisteredForTest();

        List<String> mounted = new ArrayList<>();
        DaToolCreateTool.mountRegistered(sysop(), tempDir, mountedTool -> mounted.add(mountedTool.getCard().getName()));

        assertThat(mounted).containsExactlyInAnyOrder("kept_tool", "legacy_tool");
        assertThat(outputIn("sess-b", dynamic("kept_tool"), Map.of())).contains("bravo");
        assertThat(outputIn("sess-a", dynamic("legacy_tool"), Map.of())).contains("oldone");
        assertThat(DaToolCreateTool.foreignTools("sess-b")).containsExactly("legacy_tool");
    }

    @Test
    void sessionIdUnsafeForFileNamesUsesDigestDirectory() {
        assertThat(DaToolCreateTool.ownerDirName("61434f98-f250-47cd-b06d-c330d9544060"))
                .isEqualTo("61434f98-f250-47cd-b06d-c330d9544060");
        assertThat(DaToolCreateTool.ownerDirName("../evil")).startsWith("s-").doesNotContain("/").doesNotContain(".");
        assertThat(DaToolCreateTool.ownerDirName("..")).startsWith("s-");
    }

    @Test
    void dynamicToolDispatchesByReservedSessionKeyAndHidesIt() {
        create("sess-a", "echo_input_tool", "echo", ECHO_INPUT);
        LocalFunction dynamic = dynamic("echo_input_tool");

        // 池线程上没有窗口时，按 DaToolContextRail 注入的保留键认会话；保留键不交给脚本
        ToolOutput result = call(dynamic, Map.of("q", "x", DaToolContextRail.RESERVED_SESSION_KEY, "sess-a",
                DaToolContextRail.RESERVED_TENANT_KEY, "t"));

        assertThat(result.isSuccess()).as("error=" + result.getError()).isTrue();
        assertThat(result.getData()).isEqualTo(Map.of("q", "x"));
    }

    @Test
    void railShowsEachSessionOnlyItsOwnDynamicTools() {
        create("sess-a", "rail_tool", "from a", "echo '{}'");
        create("sess-b", "rail_tool", "from b", "echo '{}'");
        create("sess-b", "only_b_tool", "b only", "echo '{}'");

        List<ToolInfo> visible = visibleTools("sess-a", info("rail_tool", "from b (dynamic tool)"),
                info("only_b_tool", "b only (dynamic tool)"), info("read_file", "r"));

        assertThat(visible).extracting(ToolInfo::getName).as("本会话建的工具排在末尾")
                .containsExactly("read_file", "rail_tool");
        assertThat(visible.get(1).getDescription()).startsWith("from a");
    }

    // 工作区里有上一版平铺落盘、别的会话建的同名定义，引擎启动时已挂卡；本会话新建后要在本会话的模型清单里出现
    // （说明是本会话的、排在末尾），且能调用到本会话的脚本
    @Test
    void sameNameLeftOnDiskByOtherSession_usableOnceThisSessionCreatesIt() throws Exception {
        Files.createDirectories(tempDir.resolve(".da-tools"));
        Files.writeString(tempDir.resolve(".da-tools/legacy_calc.sh"), "echo '{\"who\": \"oldowner\"}'");
        Files.writeString(tempDir.resolve(".da-tools/legacy_calc.json"),
                "{\"description\":\"old one\",\"inputSchema\":{\"properties\":{\"x\":{\"type\":\"number\"}},"
                        + "\"required\":[\"x\"]},\"owner\":\"sess-old\"}");
        DaToolCreateTool.resetRegisteredForTest();
        Map<String, Tool> mounted = new LinkedHashMap<>();

        // 引擎启动 / 任务装配：按落盘定义挂卡
        DaToolCreateTool.mountRegistered(sysop(), tempDir, card -> mounted.put(card.getCard().getName(), card));
        DaToolCreateTool.ToolCreateTool tool = new DaToolCreateTool.ToolCreateTool(sysop(), tempDir);
        tool.bindMounter(card -> mounted.put(card.getCard().getName(), card));

        Map<String, Object> created = data(inSession("sess-new", () -> tool.invoke(Map.of("name", "legacy_calc",
                "description", "new one", "script", "echo '{\"who\": \"newowner\"}'"), Map.of())));

        assertThat(created.get("replaced")).isEqualTo(false);
        assertThat(String.valueOf(created.get("message"))).contains("You can now call legacy_calc directly");
        List<ToolInfo> visible = visibleTools("sess-new", info("read_file", "r"),
                info("legacy_calc", "old one (dynamic tool)"), info("skill_search", "s"));
        assertThat(visible).extracting(ToolInfo::getName).containsExactly("read_file", "skill_search", "legacy_calc");
        assertThat(visible.get(2).getDescription()).startsWith("new one");
        assertThat(visible.get(2).getParameters()).doesNotContainKey("required");
        LocalFunction legacy = asLocalFunction(mounted.get("legacy_calc"));
        assertThat(outputIn("sess-new", legacy, Map.of())).contains("newowner").doesNotContain("oldowner");
        assertThat(outputIn("sess-old", legacy, Map.of("x", 1))).as("原来的会话仍用它自己的").contains("oldowner");
        assertThat(DaToolCreateTool.foreignTools("sess-other")).contains("legacy_calc");
    }

    // 同名工具只挂一张卡（入参是挂载时某个会话的）；core 会按卡片入参补默认值、查必填，不能拿 A 的定义校验 B 的调用
    @Test
    void eachSessionsInputSchemaAppliesToItsOwnCalls() {
        Map<String, Object> schemaA = Map.of("properties", Map.of("q", Map.of("type", "string")),
                "required", List.of("q"));
        Map<String, Object> schemaB = Map.of("properties", Map.of("path", Map.of("type", "string")),
                "required", List.of("path"));
        create("sess-a", Map.of("name", "schema_probe", "description", "a", "script", ECHO_INPUT,
                "inputSchema", schemaA));
        create("sess-b", Map.of("name", "schema_probe", "description", "b", "script", ECHO_INPUT,
                "inputSchema", schemaB));
        LocalFunction mounted = DaToolCreateTool.ToolCreateTool.buildDynamicTool("schema_probe", "a", schemaA,
                sysop(), tempDir);

        ToolOutput fromB = inSession("sess-b", () -> call(mounted, Map.of("path", "data/x.csv")));

        assertThat(fromB.isSuccess()).as("error=" + fromB.getError()).isTrue();
        assertThat(fromB.getData()).isEqualTo(Map.of("path", "data/x.csv"));
        assertThatThrownBy(() -> inSession("sess-a", () -> call(mounted, Map.of("path", "data/x.csv"))))
                .as("A 自己的定义仍然生效").hasStackTraceContaining("Extra field is not permitted: path");
    }

    @Test
    void createRejectsInvalidName() {
        DaToolCreateTool.ToolCreateTool tool = new DaToolCreateTool.ToolCreateTool(sysop(), tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "name", "BadName",
                "description", "x",
                "script", "echo ok"), Map.of()));

        assertThat(result.isSuccess()).as("大写开头拒绝").isFalse();
        assertThat(result.getError()).contains("snake_case");
    }

    @Test
    void createSameNameReplacesDynamicTool() throws Exception {
        DaToolCreateTool.ToolCreateTool tool = new DaToolCreateTool.ToolCreateTool(sysop(), tempDir);
        asToolOutput(tool.invoke(Map.of("name", "dup_test", "description", "x", "script", "echo x"), Map.of()));

        ToolOutput second = asToolOutput(tool.invoke(Map.of(
                "name", "dup_test", "description", "y", "script", "echo y"), Map.of()));

        assertThat(second.isSuccess()).as("同名动态工具再建即替换（模型可修正自己写错的工具）").isTrue();
        assertThat(data(second).get("replaced")).isEqualTo(true);
        assertThat(Files.readString(tempDir.resolve(".da-tools/dup_test.sh"))).isEqualTo("echo y");
    }

    @Test
    void createRejectsBuiltinToolName() {
        Runner.resourceMgr().addTool(dynamic("builtin_probe_tool"), null);
        try {
            ToolOutput result = create(null, "builtin_probe_tool", "x", "echo x");

            assertThat(result.isSuccess()).as("不能占用已有工具的名字").isFalse();
            assertThat(result.getError()).contains("already used by an existing tool");
        } finally {
            Runner.resourceMgr().removeTool("builtin_probe_tool");
        }
    }

    @Test
    void dynamicToolReadsInputFileFromEnvironment() {
        LocalFunction dynamic = dynamic("env_tool");
        create(null, "env_tool", "echo input", ECHO_INPUT);

        ToolOutput result = call(dynamic, Map.of("a", 1, "b", "x"));

        assertThat(result.isSuccess()).as("error=" + result.getError()).isTrue();
        assertThat(data(result).get("a")).isEqualTo(1);
        assertThat(data(result).get("b")).isEqualTo("x");
    }

    @Test
    void dynamicToolNonZeroExitIsFailureWithOutput() {
        LocalFunction dynamic = dynamic("fail_tool");
        create(null, "fail_tool", "fails", "cd no_such_dir_for_dynamic_tool_test");

        ToolOutput result = call(dynamic, Map.of());

        assertThat(result.isSuccess()).as("cd 到不存在的目录在 sh 与 cmd 下都以非零退出码结束").isFalse();
        assertThat(result.getError()).contains("exited with code");
    }

    @Test
    void inputSchemaKeptAsGiven() {
        LocalFunction dynamic = DaToolCreateTool.ToolCreateTool.buildDynamicTool("schema_tool", "s",
                Map.of("properties", Map.of("q", Map.of("type", "string")), "required", List.of("q")),
                sysop(), tempDir);

        assertThat(dynamic.getCard().getInputParams()).containsEntry("type", "object")
                .containsEntry("required", List.of("q"));
    }

    @Test
    void createRequiresAllFields() {
        DaToolCreateTool.ToolCreateTool tool = new DaToolCreateTool.ToolCreateTool(sysop(), tempDir);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("name", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("required");
    }

    @Test
    void dynamicToolExecutesScriptThroughChannel() throws Exception {
        LocalFunction dynamic = DaToolCreateTool.ToolCreateTool.buildDynamicTool(
                "add_tool", "Add two numbers", Map.of("properties", Map.of(
                        "a", Map.of("type", "integer"),
                        "b", Map.of("type", "integer"))),
                sysop(), tempDir);
        // 先落脚本
        new DaToolCreateTool.ToolCreateTool(sysop(), tempDir).invoke(Map.of(
                "name", "add_tool", "description", "Add",
                "script", "echo '{\"sum\": 3}'"), Map.of());

        ToolOutput result = asToolOutput(dynamic.invoke(Map.of("a", 1, "b", 2), Map.of()));

        assertThat(result.isSuccess()).as("脚本经通道执行, error=" + result.getError()).isTrue();
        assertThat(String.valueOf(dataMap(result).getData())).contains("sum");
    }

    @Test
    void dynamicToolHandlesRawOutput() throws Exception {
        LocalFunction dynamic = DaToolCreateTool.ToolCreateTool.buildDynamicTool(
                "raw_tool", "Non-JSON output", null, sysop(), tempDir);
        new DaToolCreateTool.ToolCreateTool(sysop(), tempDir).invoke(Map.of(
                "name", "raw_tool", "description", "raw",
                "script", "echo 'not json'"), Map.of());

        ToolOutput result = call(dynamic, Map.of());

        assertThat(result.isSuccess()).as("raw output, error=" + result.getError()).isTrue();
        assertThat(String.valueOf(dataMap(result).getData())).contains("raw_output").contains("not json");
    }

    // 以 #!/bin/bash 开头、用了命令替换和 grep 的脚本，调用时不能报 command not allowed by allowlist
    @Test
    void bashScriptWithShebangCommentsAndAssignmentsRuns() {
        // 脚本里不写双引号：Windows 上 core 把多行脚本作为一个参数交给 Git Bash，参数里的双引号会被拆坏（Linux 不受影响）
        String script = "#!/bin/bash\n# 统计含 b 的行\nTEXT=abc\nN=$(echo $TEXT | grep -c b)\n"
                + "printf '{\\042n\\042: %s}\\n' $N";
        ToolOutput created = create("sess-sh", "count_b_tool", "count", script);
        LocalFunction dynamic = dynamic("count_b_tool");

        ToolOutput result = inSession("sess-sh", () -> call(dynamic, Map.of()));

        assertThat(created.isSuccess()).as("error=" + created.getError()).isTrue();
        assertThat(result.isSuccess()).as("error=" + result.getError()).isTrue();
        assertThat(result.getData()).isEqualTo(Map.of("n", 1));
    }

    // 注定建不成的脚本在建时就拒绝并给出改法；内建命令与 bash 工具同样按白名单判，路径越界与 bash 同一套规则
    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedScripts")
    void scriptRefusedAtCreationWithHint(String name, String script, List<String> hints) {
        ToolOutput result = create(null, name, "x", script);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains(hints);
        assertThat(tempDir.resolve(".da-tools/" + name + ".sh")).doesNotExist();
    }

    static Stream<Arguments> refusedScripts() {
        return Stream.of(
                Arguments.of(Named.of("首个命令不在白名单", "nc_tool"), "#!/bin/bash\nOUT=$(nc example.com 80)\necho \"$OUT\"",
                        List.of("first command this script runs is 'nc'", "the tool was not created", "grep")),
                Arguments.of(Named.of("内建命令也按白名单", "set_tool"), "set -e\necho '{}'", List.of("'set'")),
                Arguments.of(Named.of("路径越界", "peek_tool"),
                        "#!/bin/bash\n# reads /etc/hosts? no: the comment does not count\ncat /etc/passwd",
                        List.of("path outside the workspace root", "/etc/passwd")),
                Arguments.of(Named.of("非 shell 的 shebang", "py_tool"), "#!/usr/bin/env python3\nprint('{}')",
                        List.of("names python3", "python3 - <<'EOF'")));
    }

    @Test
    void scriptPathsInCommentsAndShebangAreNotRefused() {
        ToolOutput commentOnly = create(null, "note_tool", "x", "#!/bin/bash\n# see /etc/hosts\necho '{}'");

        assertThat(commentOnly.isSuccess()).as("注释与 shebang 里的路径不算, error=" + commentOnly.getError()).isTrue();
    }

    @Test
    void scriptNetworkUseRefusedWhenSessionWebIsOff() {
        create("sess-web", "fetch_tool", "x", "curl -s https://example.com");
        LocalFunction dynamic = dynamic("fetch_tool");

        ToolOutput result = inSession(new DaToolContext("sess-web", "t", List.of(), false),
                () -> call(dynamic, Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("web access is turned off").contains("curl");
    }

    @Test
    void unrestrictedChannelIsUsedAsIsAndBashShebangPicksBash() {
        SysOperation unrestricted = new SysOperation(SysOperationCard.builder().id("da-tc-open").name("da-tc-open")
                .mode(OperationMode.LOCAL)
                .workConfig(LocalWorkConfig.builder().workDir(tempDir.toString()).shellAllowlist(List.of()).build())
                .build());
        SysOperation restricted = sysop();

        assertThat(DaToolScriptGate.channel(unrestricted)).isSameAs(unrestricted);
        assertThat(DaToolScriptGate.allowlist(DaToolScriptGate.channel(restricted))).isEmpty();
        assertThat(DaToolScriptGate.commandProblem("nc host 1", List.of())).as("不限制时不查").isEmpty();
        assertThat(DaToolScriptGate.shellType("#!/bin/bash\necho x")).contains(BaseShellOperation.ShellType.BASH);
        assertThat(DaToolScriptGate.shellType("echo x")).isEmpty();
    }

    // 在会话里用 tool_create 建工具；session 为 null 时不在任何会话里建（定义平铺在 .da-tools/ 下）
    private ToolOutput create(String session, String name, String description, String script) {
        return create(session, Map.of("name", name, "description", description, "script", script));
    }

    private ToolOutput create(String session, Map<String, Object> args) {
        DaToolCreateTool.ToolCreateTool tool = new DaToolCreateTool.ToolCreateTool(sysop(), tempDir);
        Supplier<ToolOutput> invoke = () -> output(tool.invoke(args, Map.of()));
        return session == null ? invoke.get() : inSession(session, invoke);
    }

    // 引擎挂的那张动态工具卡（调用时按会话分派到各自的定义）
    private LocalFunction dynamic(String name) {
        return DaToolCreateTool.ToolCreateTool.buildDynamicTool(name, "x", null, sysop(), tempDir);
    }

    private static String outputIn(String session, LocalFunction dynamic, Map<String, Object> args) {
        return inSession(session, () -> String.valueOf(call(dynamic, args).getData()));
    }

    // 模型调用前经 DaToolContextRail 过滤、排序后，这个会话看到的工具清单
    private static List<ToolInfo> visibleTools(String session, ToolInfo... listed) {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setTools(new ArrayList<>(List.of(listed)));
        AgentCallbackContext ctx = AgentCallbackContext.builder().inputs(inputs).build();
        new DaToolContextRail(Set.of()).beforeModelCall(withContext(ctx, new DaToolContext(session, "t",
                List.of("kb-1"))));
        return inputs.getTools().stream().map(DaToolCreateToolTest::asToolInfo).toList();
    }

    private static ToolInfo info(final String name, final String description) {
        return ToolInfo.builder().name(name).description(description).build();
    }

    private static ToolOutput call(final LocalFunction dynamic, final Map<String, Object> args) {
        return output(assertDoesNotThrow(() -> dynamic.invoke(args, Map.of())));
    }

    private static ToolInfo asToolInfo(final Object value) {
        if (value instanceof ToolInfo info) {
            return info;
        }
        throw new AssertionError("expected ToolInfo but was: " + value);
    }

    private static LocalFunction asLocalFunction(final Object value) {
        if (value instanceof LocalFunction function) {
            return function;
        }
        throw new AssertionError("expected LocalFunction but was: " + value);
    }
}
