/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.core.sysop.local.LocalFsOperation;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 本地技能六件行为测试——检索/列举/调用（inline 与模式闸）与增改删热刷新。
 */
class DaSkillToolsTest {
    @TempDir
    Path tempDir;

    private Path skillsRoot;

    private SkillManager manager;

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
     * 取键值为嵌套 Map（先检查实际类型）。
     *
     * @param data data Map
     * @param key 键名
     * @return 嵌套 Map（类型不符抛 AssertionError）
     */
    private static Map<?, ?> dataMapValue(final Map<?, ?> data, final String key) {
        if (data.get(key) instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected map for " + key + " but was: " + data.get(key));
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
     * 准备注册表与技能目录。
     */
    @BeforeEach
    void setUp() {
        skillsRoot = tempDir.resolve("skills");
        manager = new SkillManager("da-skill-tools-test", ignored -> new LocalFsOperation(null));
        new DaSkillTools.SkillCreateTool(manager, skillsRoot).invoke(Map.of(
                "name", "deep-dive",
                "description", "对单一主题做深度拆解",
                "prompt", "按背景/方法/结论三段拆解主题。"), Map.of());
    }

    @Test
    void searchFiltersByNameAndDescription() {
        DaSkillTools.SkillSearchTool tool = new DaSkillTools.SkillSearchTool(manager);

        ToolOutput byName = asToolOutput(tool.invoke(Map.of("query", "DEEP"), Map.of()));
        ToolOutput byNone = asToolOutput(tool.invoke(Map.of(), Map.of()));
        ToolOutput byMiss = asToolOutput(tool.invoke(Map.of("query", "不存在的词"), Map.of()));

        assertThat((dataMap(byName)).get("total")).isEqualTo(1);
        assertThat((dataMap(byNone)).get("total")).isEqualTo(1);
        assertThat((dataMap(byMiss)).get("total")).isEqualTo(0);
    }

    @Test
    void listReturnsActiveSkills() {
        DaSkillTools.ListSkillsTool tool = new DaSkillTools.ListSkillsTool(manager);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(), Map.of()));

        assertThat((dataMap(result)).get("total")).isEqualTo(1);
        assertThat(dataListKey(dataMap(result), "skills"))
                .first().asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("name", "deep-dive").containsEntry("status", "active");
    }

    @Test
    void invokeInlineReturnsInstructions() {
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "拆解检索层方案"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        Map<?, ?> data = dataMap(result);
        assertThat(data.get("mode")).isEqualTo("inline");
        assertThat(String.valueOf(data.get("content"))).contains("三段拆解");
        assertThat(String.valueOf(dataMapValue(data, "skill").get("name"))).isEqualTo("deep-dive");
    }

    @Test
    void invokeHighCostRequiresConfirmThenExecutes() {
        new DaSkillTools.SkillCreateTool(manager, skillsRoot).invoke(Map.of(
                "name", "big-preprocess",
                "description", "[高成本/按需触发]重预处理全量知识库",
                "prompt", "跑全量预处理。"), Map.of());
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager);

        ToolOutput gate = asToolOutput(tool.invoke(Map.of(
                "skill_name", "big-preprocess", "input", "全量重建"), Map.of()));

        assertThat(gate.isSuccess()).isTrue();
        assertThat(dataBool(dataMap(gate), "confirmationRequired")).isTrue();
        assertThat(String.valueOf((dataMap(gate)).get("message"))).contains("confirm=true");

        ToolOutput confirmed = asToolOutput(tool.invoke(Map.of(
                "skill_name", "big-preprocess", "input", "全量重建", "confirm", true), Map.of()));

        assertThat(confirmed.isSuccess()).isTrue();
        assertThat(String.valueOf((dataMap(confirmed)).get("content"))).contains("全量预处理");
    }

    @Test
    void invokeHighCostIgnoredConfirmForNormalSkills() {
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "普通技能不受闸门影响", "confirm", false), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(dataValue(dataMap(result), "confirmationRequired")).isNull();
        assertThat(String.valueOf((dataMap(result)).get("content"))).contains("三段拆解");
    }

    @Test
    void invokeUnknownSkillRejected() {
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "ghost", "input", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("not found");
    }

    @Test
    void forkModeExplicitlyUnsupported() {
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "x", "mode", "fork"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("not supported").contains("inline");
    }

    @Test
    void inlineContentCarriesSkillBodyWithoutFrontmatter() {
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "拆解检索层方案", "mode", "inline"), Map.of()));

        String content = String.valueOf(dataMap(result).get("content"));
        assertThat(content).contains("三段拆解").contains("Task: 拆解检索层方案").doesNotContain("description:");
    }

    @Test
    void subAgentModeIsDefaultWhenRunnerAvailable() {
        List<Object[]> calls = new java.util.ArrayList<>();
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager,
                (guidance, tools, task, archive) -> {
                    calls.add(new Object[] {guidance, tools, task, archive});
                    return java.util.Optional.of(Map.of("output", "子 agent 结论"));
                });

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "拆解检索层方案"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(dataMap(result).get("mode")).isEqualTo("sub_agent");
        assertThat(dataMap(result).get("output")).isEqualTo("子 agent 结论");
        assertThat(String.valueOf(calls.get(0)[0])).contains("技能指导").contains("三段拆解")
                .doesNotContain("description:");
        assertThat(calls.get(0)[2]).isEqualTo("拆解检索层方案");
        assertThat(String.valueOf(calls.get(0)[3])).startsWith("deep-dive-");
    }

    @Test
    void forkModeRunsSubAgentWithTaskWhenNoDialogueRecorded() {
        List<String> tasks = new java.util.ArrayList<>();
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager,
                (guidance, tools, task, archive) -> {
                    tasks.add(task);
                    return java.util.Optional.of(Map.of("output", "ok"));
                });

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "x", "mode", "fork"), Map.of()));

        assertThat(dataMap(result).get("mode")).isEqualTo("fork");
        assertThat(tasks).containsExactly("x");
    }

    @Test
    void cancelledSubAgentReturnsError() {
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager,
                (guidance, tools, task, archive) -> java.util.Optional.empty());

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "x", "mode", "sub_agent"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("cancelled");
    }

    @Test
    void unknownModeRejected() {
        DaSkillTools.SkillInvokeTool tool = new DaSkillTools.SkillInvokeTool(manager,
                (guidance, tools, task, archive) -> java.util.Optional.of(Map.of()));

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "skill_name", "deep-dive", "input", "x", "mode", "background"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("inline | fork | sub_agent");
    }

    @Test
    void createRegistersAndInvokeSeesIt() {
        ToolOutput created = asToolOutput(new DaSkillTools.SkillCreateTool(manager, skillsRoot)
                .invoke(Map.of("name", "quick-scan", "description", "快速扫描",
                        "prompt", "扫一遍给要点。"), Map.of()));

        assertThat(created.isSuccess()).isTrue();
        assertThat(manager.has("quick-scan")).isTrue();
        assertThat(new DaSkillTools.SkillSearchTool(manager).invoke(Map.of(), Map.of()))
                .isNotNull();
    }

    @Test
    void createDuplicateRejected() {
        ToolOutput result = asToolOutput(new DaSkillTools.SkillCreateTool(manager, skillsRoot)
                .invoke(Map.of("name", "deep-dive", "description", "重复",
                        "prompt", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("already exists");
    }

    @Test
    void precheck_matchesInvokeErrorsBeforeConfirmation() {
        // 10-22 第五次全量 SK-11：权限钩子在确认前调 precheck，报错与执行时相同
        DaSkillTools.SkillCreateTool tool = new DaSkillTools.SkillCreateTool(manager, skillsRoot);

        assertThat(tool.precheck(Map.of("name", "deep-dive", "description", "重复", "prompt", "x")))
                .hasValueSatisfying(error -> assertThat(error).contains("already exists"));
        assertThat(tool.precheck(Map.of("name", "数字口径", "description", "d", "prompt", "x")))
                .hasValueSatisfying(error -> assertThat(error).contains("ASCII letter"));
        assertThat(tool.precheck(Map.of("name", "brand-new-skill", "description", "d", "prompt", "x"))).isEmpty();
    }

    @Test
    void updateChangesPromptAndKeepsDescription() {
        DaSkillTools.SkillUpdateTool tool = new DaSkillTools.SkillUpdateTool(manager, skillsRoot);

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "name", "deep-dive", "prompt", "新指令：五段拆解。"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat(manager.get("deep-dive").getDescription()).isEqualTo("对单一主题做深度拆解");
        ToolOutput invoked = asToolOutput(new DaSkillTools.SkillInvokeTool(manager)
                .invoke(Map.of("skill_name", "deep-dive", "input", "x"), Map.of()));
        assertThat(String.valueOf((dataMap(invoked)).get("content")))
                .contains("五段拆解");
    }

    @Test
    void updateUnknownRejected() {
        ToolOutput result = asToolOutput(new DaSkillTools.SkillUpdateTool(manager, skillsRoot)
                .invoke(Map.of("name", "ghost", "prompt", "x"), Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getError()).contains("not found");
    }

    @Test
    void deleteRemovesDirectoryAndUnregisters() {
        DaSkillTools.SkillDeleteTool tool = new DaSkillTools.SkillDeleteTool(manager, skillsRoot, null);

        ToolOutput result = asToolOutput(tool.invoke(Map.of("name", "deep-dive"), Map.of()));

        assertThat(result.isSuccess()).isTrue();
        assertThat((dataMap(result)).get("directoryRemoved")).isEqualTo(true);
        assertThat(manager.has("deep-dive")).isFalse();
        assertThat(skillsRoot.resolve("deep-dive")).doesNotExist();
    }

    /**
     * 按物化器的形态落一个中文名技能目录（目录名安全化、头部 name 写原名、受管标记“行名 + 制表符 + 来源”），
     * 并像引擎装配那样先按目录名登记。
     *
     * @param name 行名
     * @return 技能目录
     * @throws java.io.IOException 写盘失败
     */
    private Path materializeChineseSkill(final String name) throws java.io.IOException {
        Path dir = skillsRoot.resolve(com.openjiuwen.da.skill.DaSkillMaterializer.safeName(name));
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.writeString(dir.resolve("SKILL.md"), "---\nname: \"" + name
                + "\"\ndescription: \"融合三层递进检索的深度检索方法论\"\nsource: builtin\n---\n\n按 L0/L1/L2 三层检索。");
        java.nio.file.Files.writeString(dir.resolve(".da-materialized"), name + "\tbuiltin");
        manager.register(dir);
        return dir;
    }

    @Test
    void chineseSkillIsListedAndInvokedByItsOriginalName() throws Exception {
        // 10-22 实测 SK-01/SK-12：中文名技能在列表里成了 ____-2adbc83b 这类名字
        Path dir = materializeChineseSkill("深度检索");
        String dirName = dir.getFileName().toString();
        assertThat(manager.has(dirName)).as("core 按目录名登记").isTrue();

        assertThat(com.openjiuwen.da.skill.DaSkillMaterializer.adoptOriginalNames(manager)).isEqualTo(1);

        ToolOutput listed = asToolOutput(new DaSkillTools.ListSkillsTool(manager).invoke(Map.of(), Map.of()));
        assertThat(dataListKey(dataMap(listed), "skills"))
                .extracting(skill -> String.valueOf(((Map<?, ?>) skill).get("name")))
                .containsExactlyInAnyOrder("deep-dive", "深度检索");
        ToolOutput searched = asToolOutput(new DaSkillTools.SkillSearchTool(manager)
                .invoke(Map.of("query", "深度检索"), Map.of()));
        assertThat(dataListKey(dataMap(searched), "skills"))
                .extracting(skill -> String.valueOf(((Map<?, ?>) skill).get("name")))
                .containsExactly("深度检索");
        DaSkillTools.SkillInvokeTool invoke = new DaSkillTools.SkillInvokeTool(manager);
        ToolOutput byName = asToolOutput(invoke.invoke(Map.of("skill_name", "深度检索", "input", "x"), Map.of()));
        ToolOutput byOldName = asToolOutput(invoke.invoke(Map.of("skill_name", dirName, "input", "x"), Map.of()));
        assertThat(byName.isSuccess()).as("error=" + byName.getError()).isTrue();
        assertThat(String.valueOf(dataMap(byName).get("content"))).contains("三层检索");
        assertThat(byOldName.isSuccess()).as("旧的安全化名字也找得到").isTrue();
    }

    @Test
    void chineseSkillUpdateKeepsOriginalNameAndDeleteFindsIt() throws Exception {
        Path dir = materializeChineseSkill("知识库预处理");
        com.openjiuwen.da.skill.DaSkillMaterializer.adoptOriginalNames(manager);

        ToolOutput updated = asToolOutput(new DaSkillTools.SkillUpdateTool(manager, skillsRoot)
                .invoke(Map.of("name", "知识库预处理", "prompt", "新指令：先列文档。"), Map.of()));

        assertThat(updated.isSuccess()).as("error=" + updated.getError()).isTrue();
        assertThat(manager.has("知识库预处理")).as("更新后仍按原名登记").isTrue();
        assertThat(java.nio.file.Files.readString(dir.resolve("SKILL.md"))).contains("name: \"知识库预处理\"")
                .contains("先列文档");
        ToolOutput deleted = asToolOutput(new DaSkillTools.SkillDeleteTool(manager, skillsRoot, null)
                .invoke(Map.of("name", "知识库预处理"), Map.of()));
        assertThat(deleted.isSuccess()).isTrue();
        assertThat(manager.has("知识库预处理")).isFalse();
        assertThat(dir).doesNotExist();
    }

    @Test
    void originalNameFindsSkillStillRegisteredByDirectory() throws Exception {
        // 原名登记没成功（如 SKILL.md 头部还是旧的安全化名字）时，按原名算出的目录名兜底
        materializeChineseSkill("报告生成");

        ToolOutput result = asToolOutput(new DaSkillTools.SkillInvokeTool(manager)
                .invoke(Map.of("skill_name", "报告生成", "input", "x"), Map.of()));

        assertThat(result.isSuccess()).as("error=" + result.getError()).isTrue();
    }

    @Test
    void createRejectsChineseNameWithGuidanceLikeOriginal() {
        DaSkillTools.SkillCreateTool tool = new DaSkillTools.SkillCreateTool(manager, skillsRoot);

        ToolOutput chinese = asToolOutput(tool.invoke(Map.of("name", "数字口径核对", "description", "d",
                "prompt", "p"), Map.of()));
        ToolOutput leadingDigit = asToolOutput(tool.invoke(Map.of("name", "2024-check", "description", "d",
                "prompt", "p"), Map.of()));

        assertThat(chinese.isSuccess()).isFalse();
        assertThat(chinese.getError()).contains("Chinese names are not accepted").contains("description");
        assertThat(leadingDigit.isSuccess()).as("原版规则：字母开头").isFalse();
    }
}
