/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.lead.mcp.McpServiceConfig;
import com.openjiuwen.mvp.model.AgentDefinition;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自由写作检索源（2026-10-08 用户定调：「mcp、知识库都是动态的，系统有啥用啥，不要写死」；
 * 2026-10-13 用户改拍板：**MCP 保持动态，KB=def 配置语义——配了才查（+会话勾选并入），没配不查任何库**）。
 *
 * <p>锁的是 {@code OrchestratorController.freeWritingMcpCandidates} —— 自由写作的 MCP 候选名单
 * 取注册中心<b>全量</b>而非 {@code def.mcp}。可用性（健康过滤 + 实时探活）不在本方法内，由
 * {@code mergeRuntimeMcpIntoDef} 的既有链路把关，故此处只断言"名单从哪来"。
 *
 * <p>KB 侧已无回落分支（2026-10-13 删除 {@code useDynamicKbFallback}——「留空→全量」与
 * #865「不勾库=仅 def 库」隔离语义冲突，全量并入必串数据，示例生物医药公司混入实证）；KB 名单装配依赖
 * 注入的 {@code knowledgeBaseRegistry} / {@code agentBuilderService}，无纯函数接缝，由 E2E 覆盖。
 *
 * <p><b>2026-10-09 补</b>：MCP 侧判据「**def 填了用 def、留空才回落全量**」（用户定：创建页
 * 要能编辑自由写作的检索源），静态纯函数 {@link OrchestratorController#useDynamicMcpCandidates} 可直测。
 * 存量 def 的 mcp 本来就空 → 行为与改造前逐字一致。
 */
class FreeWritingDynamicRetrievalTest {
    private static McpServiceConfig cfg(String name) {
        return new McpServiceConfig(name, "http://example.invalid/mcp", "streamable-http",
            Map.of(), List.of(), null, false);
    }

    @Test
    void registryFullFetch_convertsEachToCandidateEntry() {
        List<AgentDefinition.McpServerEntry> out = OrchestratorController.freeWritingMcpCandidates(
            List.of(cfg("web-search-demo-a"), cfg("web-search-demo-b"), cfg("citation-tracing")));

        assertEquals(3, out.size());
        assertEquals(List.of("web-search-demo-a", "web-search-demo-b", "citation-tracing"),
            out.stream().map(AgentDefinition.McpServerEntry::getName).toList());
    }

    @Test
    void nameOnly_withoutUrl_backfilledByNameByMerge() {
        List<AgentDefinition.McpServerEntry> out =
            OrchestratorController.freeWritingMcpCandidates(List.of(cfg("web-search-demo-a")));

        assertEquals(1, out.size());
        assertEquals("web-search-demo-a", out.get(0).getName());
        assertTrue(out.get(0).getUrl() == null || out.get(0).getUrl().isBlank(),
            "候选只给名字——URL/鉴权由 mergeRuntimeMcpIntoDef 从注册中心回填，避免环境地址流入 def");
    }

    @Test
    void dropsNullEntriesAndBlankNames() {
        List<McpServiceConfig> all = new ArrayList<>(Arrays.asList(
            cfg("ok"), null, cfg("  "), cfg("ok2")));
        List<AgentDefinition.McpServerEntry> out = OrchestratorController.freeWritingMcpCandidates(all);

        assertEquals(List.of("ok", "ok2"), out.stream().map(AgentDefinition.McpServerEntry::getName).toList());
    }

    @Test
    void emptyRegistry_returnsEmptyListWithoutThrow() {
        assertTrue(OrchestratorController.freeWritingMcpCandidates(List.of()).isEmpty());
        assertNotNull(OrchestratorController.freeWritingMcpCandidates(null), "null 入参容错");
        assertTrue(OrchestratorController.freeWritingMcpCandidates(null).isEmpty());
    }

    // ── def 驱动（2026-10-09 用户定「创建页要能编辑自由写作的检索源」）──
    //    MCP 侧判据：**def 填了就用 def，留空才回落全量**。KB 侧无回落（2026-10-13 删，见类 javadoc）。

    private static AgentDefinition freeDef(List<AgentDefinition.McpServerEntry> mcp) {
        AgentDefinition d = new AgentDefinition();
        d.setAgentId("free_report_v1");
        d.setFreeWriting(true);
        d.setMcp(mcp);
        return d;
    }

    private static AgentDefinition.McpServerEntry mcpEntry(String name) {
        AgentDefinition.McpServerEntry e = new AgentDefinition.McpServerEntry();
        e.setName(name);
        return e;
    }

    @Test
    void freeWriting_blankDefMcp_fallsBackToFullRegistry() {
        assertTrue(OrchestratorController.useDynamicMcpCandidates(freeDef(null)), "null 视同留空");
        assertTrue(OrchestratorController.useDynamicMcpCandidates(freeDef(List.of())), "空表视同留空");
    }

    @Test
    void freeWriting_defMcpSet_usesDefNoFallback() {
        AgentDefinition withMcp = freeDef(List.of(mcpEntry("web-search-demo-a")));
        assertFalse(OrchestratorController.useDynamicMcpCandidates(withMcp),
            "def.mcp 填了 → 用 def.getMcp()，不再回落全量");
    }

    @Test
    void legacyDef_neverEntersFreeWritingBranch() {
        AgentDefinition legacy = new AgentDefinition();
        legacy.setAgentId("ivr_demo");
        legacy.setMcp(null);
        legacy.setKb(null);
        assertFalse(OrchestratorController.useDynamicMcpCandidates(legacy));
        assertFalse(OrchestratorController.useDynamicMcpCandidates(null), "null 容错");
    }
}
