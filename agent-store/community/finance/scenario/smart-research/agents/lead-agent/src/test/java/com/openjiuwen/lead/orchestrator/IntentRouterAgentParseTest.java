/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IntentRouterAgent 决策解析容错测试 —— JSON 契约失守时 salvage 恢复。
 *
 * <p>背景（2026-10-08 用户实测）：!812 历史窗口扩到 25 轮后，模型顺长上下文直接输出
 * 自然语言回答（不守 {"action",text} JSON 契约）→ parse 抛异常 → fallback no-intent
 * 欢迎语顶掉模型已答对的内容（答非所问观感）。修复：salvage 宽容恢复。
 */
class IntentRouterAgentParseTest {
    /**
     * registry stub：get 返回预置 entry（其余依赖不触碰）。 
     *
     * @param entry 条目。
     * @return 返回处理结果。
     */
    private static RegistryService registryReturning(RegistryService.AgentEntry entry) {
        return new RegistryService(null, null) {
            @Override
            public Optional<AgentEntry> get(String agentId) {
                return Optional.ofNullable(entry);
            }
        };
    }

    private static IntentRouterAgent agentWith(RegistryService registry) {
        return new IntentRouterAgent(null, registry, 50);
    }

    @Test
    void normalAnswerJsonParses() {
        IntentRouterAgent a = agentWith(registryReturning(null));
        IntentRouterAgent.RouteOrAnswer r = a.parse("{\"action\":\"answer\",\"text\":\"你好\"}");
        assertTrue(r.isAnswer());
        assertEquals("你好", r.text());
    }

    @Test
    void jsonWithSurroundingTextParses() {
        IntentRouterAgent a = agentWith(registryReturning(null));
        IntentRouterAgent.RouteOrAnswer r = a.parse("好的。{\"action\":\"answer\",\"text\":\"区别如下\"} 以上。");
        assertTrue(r.isAnswer());
        assertEquals("区别如下", r.text());
    }

    @Test
    void routeJsonParses() {
        RegistryService.AgentEntry e = new RegistryService.AgentEntry();
        e.setAgentId("report_1");
        e.setStatus("online");
        IntentRouterAgent a = agentWith(registryReturning(e));
        IntentRouterAgent.RouteOrAnswer r = a.parse("{\"action\":\"route\",\"agentId\":\"report_1\"}");
        assertFalse(r.isAnswer());
        assertEquals("report_1", r.agentId());
    }

    @Test
    void plainTextSalvagedAsAnswer() {
        // 模型未守 JSON 契约直接输出正文（长窗口高发形态，日志实锤「根据查询结果，这三类报告的区别如下：」）
        IntentRouterAgent a = agentWith(registryReturning(null));
        IntentRouterAgent.RouteOrAnswer r = a.parse("根据查询结果，这三类报告的区别如下：\n1. 信贷报告侧重偿债能力…");
        assertTrue(r.isAnswer());
        assertTrue(r.text().startsWith("根据查询结果"));
    }

    @Test
    void brokenJsonSalvagedAsAnswer() {
        // JSON 残缺（text 值含未转义引号，日志实锤 Unexpected character）→ salvage 当 answer
        IntentRouterAgent a = agentWith(registryReturning(null));
        IntentRouterAgent.RouteOrAnswer r = a.parse("{\"action\":\"answer\",\"text\":\"他说\"示例研究机构份额\"}");
        assertTrue(r.isAnswer());
        assertTrue(r.text().contains("示例研究机构"));
    }

    @Test
    void agentIdInBrokenJsonStillRoutes() {
        // 残缺 JSON 但 agentId 可提取 → 恢复 route 意图
        RegistryService.AgentEntry e = new RegistryService.AgentEntry();
        e.setAgentId("report_1");
        e.setStatus("online");
        IntentRouterAgent a = agentWith(registryReturning(e));
        IntentRouterAgent.RouteOrAnswer r = a.parse("{\"action\":\"route\",\"agentId\":\"report_1\" 缺右括号");
        assertFalse(r.isAnswer());
        assertEquals("report_1", r.agentId());
    }

    @Test
    void blankThrowsForFallback() {
        // 完全空返回仍抛异常 → 调用方走 fallback（LLM 层故障语义保留）
        IntentRouterAgent a = agentWith(registryReturning(null));
        assertThrows(IllegalStateException.class, () -> a.parse("  "));
    }

    @Test
    void routeAgentArgExtracted() {
        // route_agent 工具参数提取：正常 JSON / 坏参数
        IntentRouterAgent a = agentWith(registryReturning(null));
        assertEquals("report_1", a.extractAgentIdArg("{\"agentId\":\"report_1\"}"));
        assertEquals("", a.extractAgentIdArg(null));
        assertEquals("", a.extractAgentIdArg("not json"));
        assertEquals("", a.extractAgentIdArg("{\"other\":1}"));
    }
}
