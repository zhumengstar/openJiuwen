/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Map;

/**
 * 架构暗源/双胞胎修复测试（漂移豁免轮 4-lens findings）——锁三类结构风险：
 * ① Zhipu 工具名跨实现一致性（react-rails ZhipuWebSearchTool.TOOL_NAME 与
 *   模块 WikipediaSearchTool.TOOL_NAME 是两份独立字面量，上游改名 → 归档
 *   rail 入口过滤哑火，模块测试零红）；
 * ② wfdPin 跨相位共享（核心不变量「采集即归档→归档即可引用」——writer 的
 *   veto 必须引用 researcher 的归档集）；
 * ③ 附录游走规则 parity（rail.unarchivedUrls 与 ReportChecker.splitSections
 *   是同一规则的两份手维护实现）。
 */
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("smartresearch.process-global-tool-registry")
class ArchitectureBlindSpotLockTest {
    /**
     * ① Zhipu 工具名跨实现一致——react-rails 的 ZhipuWebSearchTool 工具名
     * 必须与模块检索工具同串（{@code "web_search"}），否则 WfdPinRail 的
     * 入口过滤（按 SEARCH_TOOL_ID）对 Zhipu 路径哑火。
     *
     * <p>mutation：上游改 ZhipuWebSearchTool.TOOL_NAME → 本断言红。
     *
     * @throws Exception 反射读取常量失败（类缺失/字段不可达）
     */
    @Test
    void zhipuToolNameMatchesModuleSearchToolId() throws Exception {
        // 反射读取 react-rails 侧常量（不 import——避免编译期绑定掩盖分叉）
        Class<?> zhipuClass = Class.forName(
                "com.openjiuwen.agents.reactrails.loopforest.search.ZhipuWebSearchTool");
        Object toolNameField = zhipuClass.getField("TOOL_NAME").get(null);
        if (toolNameField instanceof String zhipuName) {
            assertThat(zhipuName)
                    .as("react-rails ZhipuWebSearchTool.TOOL_NAME 必须与模块 SEARCH_TOOL_ID 同串"
                            + "（否则归档 rail 入口过滤对 Zhipu 路径哑火——上游改名时零红）")
                    .isEqualTo(SmartResearchBridge.SEARCH_TOOL_ID);
        } else {
            org.assertj.core.api.Assertions.fail(
                    "ZhipuWebSearchTool.TOOL_NAME 非 String：实际 " + toolNameField.getClass().getName());
        }
    }

    /**
     * ② wfdPin 跨相位共享——researcher fire AFTER_TOOL_CALL 归档的 URL，
     * writer fire BEFORE_TOOL_CALL 引用时必须在同一 pin 集内（放行）。
     * 变异：buildRoleAgent WRITER 分支改挂 new WfdPinRail() → 归档在孤儿
     * pin 里，writer 的 veto 看不到 → 补采引用被误拒。
     *
     * @throws Exception 真实 agent 装配（suite install）抛出的异常
     */
    @Test
    void researcherArchiveVisibleToWriterVeto() throws Exception {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-blindspot-test"))
                .build();

        // 模拟 researcher 相位归档一条 URL
        var researcher = sr.buildRoleAgent(SmartResearch.Role.RESEARCHER, null);
        String archivedUrl = "https://en.wikipedia.org/wiki/ARM_architecture";
        // 通过 fireCallbackEvent 在 researcher agent 上触发归档
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(SmartResearchBridge.SEARCH_TOOL_ID);
        inputs.setToolArgs(Map.of("query", "ARM"));
        inputs.setToolResult(
                Map.of("query", "ARM", "result", "text",
                        WikipediaSearchTool.SOURCES_KEY, List.of(archivedUrl)));
        var extra = AgentCallbackContext.builder()
                .agent(researcher).inputs(inputs).build();
        researcher.fireCallbackEvent(
                com.openjiuwen.core.singleagent.rail.AgentCallbackEvent.AFTER_TOOL_CALL, extra);

        // 同一 SmartResearch 实例的 writer 相位——veto 应放行（URL 已在共享 pin 里）
        assertThat(sr.archivedUrls())
                .as("researcher 归档的 URL 必须在同一实例的 pin 集内（跨相位共享不变量）")
                .contains(archivedUrl);

        // ===== writer veto 半边：已归档 URL 的写调用应直通（不拒） =====
        var writer = sr.buildRoleAgent(SmartResearch.Role.WRITER, null);
        ToolCallInputs writeInputs = new ToolCallInputs();
        writeInputs.setToolName(SmartResearchBridge.WRITE_TOOL_ID);
        writeInputs.setToolArgs(Map.of("path", "out/rpt1.md",
                        "content", "# 报告\n## 主体分析\nARM 起源 [1]。\n## 附录\n[1] ARM — "
                                + archivedUrl + "\n"));
        var writeExtra = AgentCallbackContext.builder()
                .agent(writer).inputs(writeInputs).build();
        writer.fireCallbackEvent(
                com.openjiuwen.core.singleagent.rail.AgentCallbackEvent.BEFORE_TOOL_CALL, writeExtra);
        assertThat(writeExtra.getExtra().containsKey("_skip_tool"))
                .as("writer 的 citation veto 对 researcher 已归档的 URL 应放行（不拒——共享 pin 生效）")
                .isFalse();
    }

    /**
     * ②b writer 侧 wfdPin <b>装配</b>锁：writer agent 自己 fire AFTER_TOOL_CALL（补采）
     * 的 sources 必须进入同一实例归档。上半边用例锁的是「共享同一实例」，本条锁
     * 「writer 相位根本挂了 pin」——buildRoleAgent 的 WRITER 分支漏挂 wfdPin 时
     * （工具安装不受影响），writer 补采来源全部被 veto 判为未归档拒绝，writerPrompt
     * 宣告的「补采自动计入归档」名存实亡，而全套件照绿。
     *
     * @throws Exception 真实 agent 装配（suite install）抛出的异常
     */
    @Test
    void writerBackfillArchivesIntoSharedPin() throws Exception {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-blindspot-test"))
                .build();
        String backfilledUrl = "https://example.org/writer-backfill-source";
        var writer = sr.buildRoleAgent(SmartResearch.Role.WRITER, null);
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(SmartResearchBridge.SEARCH_TOOL_ID);
        inputs.setToolArgs(Map.of("query", "补采"));
        inputs.setToolResult(
                Map.of("query", "补采", "result", "text",
                        WikipediaSearchTool.SOURCES_KEY, List.of(backfilledUrl)));
        var extra = AgentCallbackContext.builder()
                .agent(writer).inputs(inputs).build();
        writer.fireCallbackEvent(
                com.openjiuwen.core.singleagent.rail.AgentCallbackEvent.AFTER_TOOL_CALL, extra);
        assertThat(sr.archivedUrls())
                .as("writer 补采的 URL 必须进共享归档（WRITER 分支漏挂 wfdPin 在此红——"
                        + "补采来源会被 veto 误拒）")
                .contains(backfilledUrl);
    }

    /**
     * ③ 附录边界游走 parity——rail 与 ReportChecker.splitSections 对**节边界**（##
     * 开启/### 不切换/前缀判据）给出一致答案。行级扫描面**刻意分层**：rail 门对附录内
     * 所有非 # 行扫 URL（门宽——多拒不伤离线判分），checker 只把 [n] 标记行计入附录
     * 评分面（评分窄——散文不入 bodyMarkers）。变异：任一侧改边界判据 → parity 红。
     */
    @Test
    void appendixDetectionParityBetweenRailAndChecker() {
        // 消费者级 parity：rail 的 unarchivedUrls 与 checker 的附录计数
        // 对同一输入必须对「哪些行落在附录扫描面内」给出一致答案。
        // 变异：任一侧改判据（如 ### 排除条件、前缀判据）→ 行为分叉 → 红。
        String url = "https://not-archived.example/test";
        String report = "# 报告\n"
                + "## 背景与核心问题\n一句。两句。三句。\n"
                + "## 主体分析\n一句。两句。三句。四句。五句。六句。七句。八句。九句。十句。\n"
                + "## 对比结论\n一句。两句。三句。\n"
                + "## 附录\n[1] t — " + url + "\n"
                + "### 子标题\n[2] u — " + url + "\n";

        // checker 侧：附录行计数（### 后的行也计入——checker 的 ### 排除只影响标题切换，不排除行）
        ReportChecker checker = ReportCheckerVerdictTestHelper.loadFixture();
        ReportChecker.Verdict v = checker.check(report, java.util.Set.of());
        int checkerAppendixCount = v.appendixEntries();

        // checker：[1] 和 [2] 都在附录节内——精确钉（>= 会放过「误把正文行计入附录」的上漂）
        assertThat(checkerAppendixCount)
                .as("checker 附录行计数（含 ### 子标题后的行）恰为 2")
                .isEqualTo(2);
        // 正文标题含「附录」子串不得误开附录扫描面（正文 URL 行不进附录计数——
        // 上面的 ==2 已含此判别：若误判，该行会被计入导致 3）
        ReportChecker.Verdict withTrap = checker.check(
                "# 报告\n## 各厂商附录对比\n[9] trap — " + url + "\n"
                        + "## 附录\n[1] t — " + url + "\n", java.util.Set.of());
        assertThat(withTrap.appendixEntries())
                .as("正文标题「各厂商附录对比」不得把 [9] 行计入附录面")
                .isEqualTo(1);
        // rail 谓词消费者不变量：## 附录 开启，### 不切换（继续在附录内）
        assertThat(SmartResearchRails.isAppendixHeading("## 附录")).isTrue();
        assertThat(SmartResearchRails.isAppendixHeading("### 附录子标题")).isTrue();
        assertThat(SmartResearchRails.isAppendixHeading("## 主体分析")).isFalse();
        assertThat(SmartResearchRails.isAppendixHeading("## 各厂商附录对比")).isFalse();
    }

    /**
     * SB-4：畸形门接线锁——MalformedToolCallGuard 从 buildRoleAgent 装配后在真 agent
     * 上以空工具名 fire BEFORE_TOOL_CALL 必须拒（此前只有直接 new rail 的类测试，
     * 删掉装配行全套件照绿——写门换名事故的同族盲区）。
     */
    @Test
    void writerAgentDispatchesToMalformedGuardOnEmptyToolName() {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy").apiBase("http://localhost")
                .searchApiKey("dummy").model("qwen3.8-flash")
                .work(java.nio.file.Path.of("/tmp/sr-blindspot-test"))
                .build();
        var writer = sr.buildRoleAgent(SmartResearch.Role.WRITER, null);
        ToolCallInputs badInputs = new ToolCallInputs();
        badInputs.setToolName("");
        badInputs.setToolArgs(Map.of());
        var badExtra = AgentCallbackContext.builder()
                .agent(writer).inputs(badInputs).build();
        writer.fireCallbackEvent(
                com.openjiuwen.core.singleagent.rail.AgentCallbackEvent.BEFORE_TOOL_CALL, badExtra);
        assertThat(badExtra.getExtra().get("_skip_tool"))
                .as("畸形门从装配的 writer agent 上以空工具名 fire 必须拒")
                .isEqualTo(true);
    }

    /** 测试助手——加载密封夹具。 */
    static final class ReportCheckerVerdictTestHelper {
        static ReportChecker loadFixture() {
            try {
                return ReportChecker.load("bench/rpt/rpt1-sealed.json");
            } catch (java.io.IOException e) {
                throw new AssertionError("夹具加载失败", e);
            }
        }
    }
}