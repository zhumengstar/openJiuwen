/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

/**
 * E1 装置 rail 测试：引用归档（URL 提取/尾标点归一/查询计数/出口无关性）
 * 与 citation-veto（拒伪造 URL/2 次逃生/非附录不管/draft 不管）。
 * 每断言对应 rail 的可独立变异分支（mutation-RED 靶）。
 */
class ReportRailsTest {
    private static ToolCallInputs toolInputs(String name, Object args) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(name);
        inputs.setToolArgs(args);
        return inputs;
    }

    private static AgentCallbackContext ctx(final ToolCallInputs inputs,
            final AgentCallbackContext extra) {
        AgentCallbackContext context = extra == null ? new AgentCallbackContext() : extra;
        context.setInputs(inputs);
        return context;
    }

    private static ToolCallInputs searchDone(final Object result) {
        ToolCallInputs fixtureTool = toolInputs("web_search", Map.of("query", "arm riscv"));
        fixtureTool.setToolResult(result);
        return fixtureTool;
    }

    /**
     * 归档：结果文本 URL 全量入档（缓存命中/failover 出口无关——只看结果）。
     */
    @Test
    void archiveCollectsUrlsFromAnyResultShape() {
        ReportBenchE2eTest.CitationArchiveRail rail =
                new ReportBenchE2eTest.CitationArchiveRail();
        rail.afterToolCall(ctx(searchDone(Map.of("result",
                "[1] ARM history (https://a.example.com/x) \n"
                + "[2] RISC-V — https://b.example.com/y。")), new AgentCallbackContext()));
        rail.afterToolCall(ctx(searchDone(Map.of("result",
                "cached: https://a.example.com/x ")), new AgentCallbackContext()));
        assertThat(rail.urls()).containsExactlyInAnyOrder(
                "https://a.example.com/x", "https://b.example.com/y");
        assertThat(rail.queries()).as("两次 web_search 各计一次").isEqualTo(2);
    }

    /**
     * 归档边界：尾标点（）。]，）截除；非搜索工具不入档。
     */
    @Test
    void archiveStripsTrailingPunctAndIgnoresOtherTools() {
        ReportBenchE2eTest.CitationArchiveRail rail =
                new ReportBenchE2eTest.CitationArchiveRail();
        rail.afterToolCall(ctx(searchDone(Map.of("result",
                "see https://c.example.com/z），next")), new AgentCallbackContext()));
        ToolCallInputs fixtureTool4 = toolInputs("read_file", Map.of());
        fixtureTool4.setToolResult(Map.of("text",
                        "https://should-not-archive.example.com"));
        rail.afterToolCall(ctx(fixtureTool4,
                new AgentCallbackContext()));
        assertThat(rail.urls()).containsExactly("https://c.example.com/z");
        assertThat(rail.queries()).as("一次 web_search 计 1，read_file 不计").isEqualTo(1);
    }

    /**
     * veto：附录含未归档 URL → 拒（skip 三件套）；归档齐全 → 放行。
     *
     * @param work 工件根目录
     */
    @Test
    void vetoRejectsUnarchivedAppendixUrl(@TempDir Path work) {
        ReportBenchE2eTest.CitationArchiveRail archive =
                new ReportBenchE2eTest.CitationArchiveRail();
        archive.afterToolCall(ctx(searchDone(Map.of("result",
                "https://real.example.com/a")), new AgentCallbackContext()));
        ReportBenchE2eTest.CitationVetoRail veto =
                new ReportBenchE2eTest.CitationVetoRail(archive, work);

        AgentCallbackContext extra = new AgentCallbackContext();
        ToolCallInputs bad = toolInputs("write_artifact", Map.of("path", "out/rpt1.md", "content",
                        "## 附录\n[1] x — https://fake.example.org/f\n"));
        veto.beforeToolCall(ctx(bad, extra));
        assertThat(extra.getExtra().get("_skip_tool")).as("伪造 URL 必拒").isEqualTo(true);
        assertThat(String.valueOf(bad.getToolResult())).contains("did not come from");
        assertThat(veto.rejections()).isEqualTo(1);

        AgentCallbackContext extra2 = new AgentCallbackContext();
        ToolCallInputs good = toolInputs("write_artifact", Map.of("path", "out/rpt1.md", "content",
                        "## 附录\n[1] x — https://real.example.com/a\n"));
        veto.beforeToolCall(ctx(good, extra2));
        assertThat(extra2.getExtra().get("_skip_tool")).as("归档齐全放行").isNull();
    }

    /**
     * veto 逃生门：连续拒 2 次后第 3 次放行并置 escaped（acceptPartial 谱系）。
     *
     * @param work 工件根目录
     */
    @Test
    void vetoEscapeDoorAfterTwoRejections(@TempDir Path work) {
        ReportBenchE2eTest.CitationArchiveRail archive =
                new ReportBenchE2eTest.CitationArchiveRail();
        ReportBenchE2eTest.CitationVetoRail veto =
                new ReportBenchE2eTest.CitationVetoRail(archive, work);
        for (int attempt = 1; attempt <= 3; attempt++) {
            AgentCallbackContext extra = new AgentCallbackContext();
            veto.beforeToolCall(ctx(toolInputs("write_artifact", Map.of("path", "out/rpt1.md", "content",
                            "## 附录\n[1] x — https://fake.example.org/f\n")), extra));
            if (attempt <= 2) {
                assertThat(extra.getExtra().get("_skip_tool")).as("第 " + attempt + " 次拒")
                        .isEqualTo(true);
            } else {
                assertThat(extra.getExtra().get("_skip_tool")).as("第三次逃生放行").isNull();
            }
        }
        assertThat(veto.escaped()).isTrue();
    }

    /**
     * veto 作用域：正文（非附录）URL 不管；draft 工件不管。
     *
     * @param work 工件根目录
     */
    @Test
    void vetoIgnoresBodyUrlsAndDrafts(@TempDir Path work) {
        ReportBenchE2eTest.CitationArchiveRail archive =
                new ReportBenchE2eTest.CitationArchiveRail();
        ReportBenchE2eTest.CitationVetoRail veto =
                new ReportBenchE2eTest.CitationVetoRail(archive, work);
        AgentCallbackContext extra = new AgentCallbackContext();
        veto.beforeToolCall(ctx(toolInputs("write_artifact", Map.of("path", "out/rpt1.md", "content",
                        "正文提到 https://anywhere.example.org 也放行")), extra));
        assertThat(extra.getExtra().get("_skip_tool")).as("正文 URL 不管").isNull();
        veto.beforeToolCall(ctx(toolInputs("write_artifact", Map.of("path", "out/notes.md", "content",
                        "## 附录\n[1] x — https://fake.example.org/f\n")), extra));
        assertThat(extra.getExtra().get("_skip_tool")).as("非 rpt1.md 工件不管").isNull();
        assertThat(veto.rejections()).isZero();
    }
}
