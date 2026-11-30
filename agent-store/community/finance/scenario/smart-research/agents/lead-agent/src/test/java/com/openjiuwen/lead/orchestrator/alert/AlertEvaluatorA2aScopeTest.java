/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import com.openjiuwen.lead.orchestrator.RegistryService.AgentEntry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AlertEvaluator 的 A2A 作用域测试 —— 三条「指标型」规则只对 A2A 智能体评估。
 *
 * <p>背景（live 取证）：HIGH_LATENCY/HIGH_CONCURRENCY/HIGH_ERROR_RATE 度量的是
 * lead→子智能体 <b>A2A 往返</b>与副本负载，而注册表内智能体多为进程内
 * （{@code internal://example.internal/…}），A2A 智能体极少被调用 →
 * 进程内 Agent 被持续误评，产出常驻僵尸告警（HIGH_LATENCY 每 30 分钟一条，其中一条
 * 只有 5 次调用、19 天没被调用过）。修法：判据落在 {@link AgentEntry#isInProcess()}，
 * 进程内 Agent 不评估这三条；全部为进程内时等价于「无 A2A 智能体则不再监控告警」。
 *
 * <p>AGENT_DEAD 不受影响（它反映真实存活性，与 A2A 往返无关）。
 */
class AlertEvaluatorA2aScopeTest {
    /** 记录型 fake notifier。 */
    private static final class RecordingNotifier implements AlertNotifier {
        final List<Alert> sent = new ArrayList<>();

        @Override
        public void notify(Alert alert) {
            sent.add(alert);
        }

        @Override
        public boolean isEnabled() {
            return true;
        }
    }

    /**
     * 静默期 0 = 不抑制，免时钟注入。 
     *
     * @param n 参数 n。
     * @return 返回处理结果。
     */
    private static AlertEvaluator evaluator(RecordingNotifier n) {
        return new AlertEvaluator(List.of(n), 0);
    }

    /**
     * 延迟 45s（> 30s 阈值）、负载 0、错误率 0 的条目。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @return 返回处理结果。
     */
    private static AgentEntry slowEntry(String agentId, String endpoint) {
        AgentEntry e = new AgentEntry();
        e.setAgentId(agentId);
        e.setDisplayName(agentId);
        e.setEndpoint(endpoint);
        e.setStatus("online");
        e.setAvgLatencyMs(45_000L);
        e.setTotalCalls(1);
        e.setSuccessCalls(1);
        return e;
    }

    /**
     * 并发 95%、延迟 45s、错误率 50%（20 次调用 10 次失败）的条目 —— 三条规则全触发。 
     *
     * @param agentId 智能体ID。
     * @param endpoint 端点。
     * @return 返回处理结果。
     */
    private static AgentEntry tripleEntry(String agentId, String endpoint) {
        AgentEntry e = new AgentEntry();
        e.setAgentId(agentId);
        e.setDisplayName(agentId);
        e.setEndpoint(endpoint);
        e.setStatus("online");
        e.setLoadRatio(0.95);
        e.setAvgLatencyMs(45_000L);
        e.setTotalCalls(20);
        e.setSuccessCalls(10);
        return e;
    }

    @Test
    void inProcessAgent_highLatencyNoAlert() {
        RecordingNotifier n = new RecordingNotifier();
        evaluator(n).evaluate(slowEntry("free_report_v1", "internal://example.internal/free_report_v1"), null);

        assertTrue(n.sent.isEmpty(),
                "进程内 Agent 不经 A2A 往返，平均延迟对其无意义 → 不得产出 HIGH_LATENCY");
    }

    @Test
    void a2aAgent_highLatencyAlerts() {
        RecordingNotifier n = new RecordingNotifier();
        evaluator(n).evaluate(slowEntry("demo_credit_agent_v1", "http://__YOUR_IP_ADDRESS__:__YOUR_PORT__"), null);

        assertEquals(1, n.sent.size(), "真 A2A（HTTP 端点）智能体仍按原口径告警");
        assertEquals(AlertRule.HIGH_LATENCY, n.sent.get(0).rule());
    }

    @Test
    void inProcessAgent_allThreeMetricRulesNoAlert() {
        RecordingNotifier n = new RecordingNotifier();
        evaluator(n).evaluate(tripleEntry("demo_agent_001", "internal://example.internal/demo_agent_001"), null);

        assertTrue(n.sent.isEmpty(),
                "并发/延迟/错误率三条同属 A2A 指标型规则，进程内 Agent 一律不评估");
    }

    @Test
    void a2aAgent_allThreeMetricRulesAlert() {
        RecordingNotifier n = new RecordingNotifier();
        evaluator(n).evaluate(tripleEntry("demo_credit_agent_v1", "http://__YOUR_IP_ADDRESS__:__YOUR_PORT__"), null);

        assertEquals(3, n.sent.size(), "A2A 智能体三条规则各触发一次");
        List<AlertRule> rules = n.sent.stream().map(Alert::rule).toList();
        assertTrue(rules.contains(AlertRule.HIGH_CONCURRENCY), "应含 HIGH_CONCURRENCY");
        assertTrue(rules.contains(AlertRule.HIGH_LATENCY), "应含 HIGH_LATENCY");
        assertTrue(rules.contains(AlertRule.HIGH_ERROR_RATE), "应含 HIGH_ERROR_RATE");
    }

    @Test
    void agentDead_unaffectedByInProcessCriterion() {
        RecordingNotifier n = new RecordingNotifier();
        AgentEntry dead = new AgentEntry();
        dead.setAgentId("free_report_v1");
        dead.setDisplayName("free_report_v1");
        dead.setEndpoint("internal://example.internal/free_report_v1");
        dead.setStatus("dead");

        evaluator(n).evaluate(dead, null);

        assertEquals(1, n.sent.size(), "存活性告警与 A2A 往返无关，进程内 Agent 判 dead 仍要报");
        assertEquals(AlertRule.AGENT_DEAD, n.sent.get(0).rule());
    }

    @Test
    void allInProcessAgents_zeroAlerts() {
        RecordingNotifier n = new RecordingNotifier();
        AlertEvaluator ev = evaluator(n);

        // 模拟 scanHeartbeats 一轮：注册表里全是进程内 Agent
        for (String id : List.of("free_report_v1", "demo_agent_002", "demo_agent_001")) {
            ev.evaluate(slowEntry(id, "internal://example.internal/" + id), null);
        }

        assertTrue(n.sent.isEmpty(), "无 A2A 智能体时不再产出任何指标型告警");
    }

    @Test
    void blankEndpoint_evaluatedByOriginalCriterion() {
        RecordingNotifier n = new RecordingNotifier();
        // endpoint 未知（历史数据/未注册副本）：不当作进程内，保持 fail-open 不隐藏告警
        evaluator(n).evaluate(slowEntry("legacy_agent", null), null);

        assertFalse(n.sent.isEmpty(), "endpoint 未知时不得静默丢弃告警（fail-open）");
    }
}
