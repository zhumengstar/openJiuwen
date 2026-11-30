/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.tokenusage;

import com.openjiuwen.gateway.config.TokenUsageRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 业务智能体归集口径（{@link BusinessAgentLedger}）回归锁。
 *
 * <p>背景：概览页「业务智能体 Token 消耗 Top5」曾把内部记账桶当业务智能体列出来——
 * {@code lead-intent}（lead 自己的意图识别调用）与 {@code collector-__common__}
 * （公共取材的兜底 id）。它们在库里是真实 LLM 调用、该记账，但**不是业务智能体**。
 *
 * <p>本平台纯 jar 交付、前端客户自研 ⇒ 这套判定必须在**接口侧**给出（{@code byBusinessAgent}），
 * 不能推给客户前端实现。
 */
class BusinessAgentLedgerTest {
    private static final Set<String> KNOWN = Set.of("report_1791508303284", "free_report_v1");

    /** AgentHealthAgg 是投影接口，测试里用 record 实现。 */
    private record Agg(String agentId, Long tokens, Long totalCalls, Long successCalls, Long failedCalls)
            implements TokenUsageRepository.AgentHealthAgg {
        @Override
        public String getAgentId() {
            return agentId;
        }
        @Override
        public Long getTokens() {
            return tokens;
        }
        @Override
        public Long getTotalCalls() {
            return totalCalls;
        }
        @Override
        public Long getSuccessCalls() {
            return successCalls;
        }
        @Override
        public Long getFailedCalls() {
            return failedCalls;
        }
    }

    private static Agg agg(String id, long tokens) {
        return new Agg(id, tokens, 1L, 1L, 0L);
    }

    @Test
    @DisplayName("带角色前缀且父 id 已注册 → 剥前缀归到父智能体")
    void stripsPrefixWhenParentRegistered() {
        assertEquals("report_1791508303284",
                BusinessAgentLedger.toBusinessAgentId("writer-report_1791508303284", KNOWN).orElse(null));
        assertEquals("report_1791508303284",
                BusinessAgentLedger.toBusinessAgentId("collector-report_1791508303284", KNOWN).orElse(null));
        assertEquals("free_report_v1",
                BusinessAgentLedger.toBusinessAgentId("deepagent-free_report_v1", KNOWN).orElse(null));
    }

    @Test
    @DisplayName("★ 内部记账桶不进榜单：lead-intent（意图识别）与 collector-__common__（公共取材）")
    void excludesInternalBuckets() {
        List<BusinessAgentLedger.Row> rows = BusinessAgentLedger.rows(List.of(
                agg("free_report_v1", 2_297_676L),
                agg("lead-intent", 6_002L),
                agg("collector-__common__", 20_631L)), KNOWN);

        assertEquals(1, rows.size(), "只有已注册的业务智能体该留下");
        assertEquals("free_report_v1", rows.get(0).agentId());
        assertEquals(2_297_676L, rows.get(0).tokens(), "被滤掉的行不得把 token 混进来");
    }

    @Test
    @DisplayName("父 id 未注册的带前缀行（历史脏行）也不进榜单")
    void excludesDirtyPrefixedRows() {
        List<BusinessAgentLedger.Row> rows = BusinessAgentLedger.rows(List.of(
                agg("collector-ivr-chapter-3", 100L),
                agg("writer-report_gone", 200L),
                agg("free_report_v1", 10L)), KNOWN);

        assertEquals(1, rows.size());
        assertEquals("free_report_v1", rows.get(0).agentId());
    }

    @Test
    @DisplayName("同一智能体的多个执行角色合并成一行，token / 调用数相加")
    void mergesRolesIntoOneRow() {
        List<BusinessAgentLedger.Row> rows = BusinessAgentLedger.rows(List.of(
                new Agg("writer-report_1791508303284", 100L, 10L, 9L, 1L),
                new Agg("collector-report_1791508303284", 50L, 5L, 5L, 0L),
                new Agg("deepagent-report_1791508303284", 25L, 2L, 2L, 0L)), KNOWN);

        assertEquals(1, rows.size());
        BusinessAgentLedger.Row r = rows.get(0);
        assertEquals("report_1791508303284", r.agentId());
        assertEquals(175L, r.tokens());
        assertEquals(17L, r.totalCalls());
        assertEquals(16L, r.successCalls());
        assertEquals(1L, r.failedCalls());
    }

    @Test
    @DisplayName("按 tokens 降序（榜单取前 N 的前提）")
    void sortedByTokensDesc() {
        List<BusinessAgentLedger.Row> rows = BusinessAgentLedger.rows(List.of(
                agg("free_report_v1", 10L),
                agg("writer-report_1791508303284", 100L)), KNOWN);

        assertEquals(List.of("report_1791508303284", "free_report_v1"),
                rows.stream().map(BusinessAgentLedger.Row::agentId).toList());
    }

    @Test
    @DisplayName("空输入 / null 字段不抛")
    void emptyAndNullSafe() {
        assertTrue(BusinessAgentLedger.rows(List.of(), KNOWN).isEmpty());
        assertTrue(BusinessAgentLedger.rows(null, KNOWN).isEmpty());
        assertTrue(BusinessAgentLedger.rows(
                List.of(new Agg("free_report_v1", null, null, null, null)), KNOWN).get(0).tokens() == 0L);
    }
}
