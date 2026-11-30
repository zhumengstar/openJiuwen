/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import com.openjiuwen.lead.orchestrator.RegistryService.AgentEntry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AlertEvaluator 防抖静默期测试 —— 治调度频率重复告警刷屏。
 *
 * <p>背景（2026-10-08 live 取证）：HealthMonitor.scanHeartbeats 每 5s 对所有 online Agent
 * 全量调 evaluate，McpHealthMonitor 每 30s 复评掉线伪条目——无防抖时同一告警按调度频率
 * 重复刷 lead-agent.log（一日 2000+ 行同文 WARN）。
 *
 * <p>静默期经包级构造器注入：Long.MAX_VALUE = 必抑制（同毫秒调用也拦），
 * 0 = 不抑制（同毫秒调用也放行）——免时钟注入与睡眠。
 */
class AlertEvaluatorQuietPeriodTest {
    /** 记录型 fake notifier（isEnabled 恒 true）。 */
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
     * 高延迟 online 条目：avgLatencyMs=45s &gt; 30s 阈值 → 只触发 HIGH_LATENCY（loadRatio=0/totalCalls=1 不触发其他规则）。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    private static AgentEntry slowEntry(String agentId) {
        AgentEntry e = new AgentEntry();
        e.setAgentId(agentId);
        e.setDisplayName(agentId);
        e.setStatus("online");
        e.setAvgLatencyMs(45_000L);
        e.setTotalCalls(1);
        e.setSuccessCalls(1);
        return e;
    }

    @Test
    void sameRuleSuppressedWithinQuietPeriod() {
        RecordingNotifier notifier = new RecordingNotifier();
        AlertEvaluator evaluator = new AlertEvaluator(List.of(notifier), Long.MAX_VALUE);

        evaluator.evaluate(slowEntry("a1"), null);
        evaluator.evaluate(slowEntry("a1"), null);
        evaluator.evaluate(slowEntry("a1"), null);

        assertEquals(1, notifier.sent.size(), "同 Agent 同规则静默期内只告警一次（调度频率重复评估被收敛）");
        assertEquals(AlertRule.HIGH_LATENCY, notifier.sent.get(0).rule());
    }

    @Test
    void reFiresAfterQuietPeriodElapses() {
        RecordingNotifier notifier = new RecordingNotifier();
        AlertEvaluator evaluator = new AlertEvaluator(List.of(notifier), 0);

        evaluator.evaluate(slowEntry("a1"), null);
        evaluator.evaluate(slowEntry("a1"), null);

        assertEquals(2, notifier.sent.size(), "静默期 0 = 不抑制：持续超阈值的长期事故获得周期性提醒，无永久抑制");
    }

    @Test
    void differentAgentsAndRulesIndependent() {
        RecordingNotifier notifier = new RecordingNotifier();
        AlertEvaluator evaluator = new AlertEvaluator(List.of(notifier), Long.MAX_VALUE);

        evaluator.evaluate(slowEntry("a1"), null);
        evaluator.evaluate(slowEntry("a2"), null);
        assertEquals(2, notifier.sent.size(), "不同 Agent 键独立");

        AgentEntry dead = new AgentEntry();
        dead.setAgentId("a1");
        dead.setDisplayName("a1");
        dead.setStatus("dead");
        dead.setTotalCalls(0);
        evaluator.evaluate(dead, null);
        assertEquals(3, notifier.sent.size(), "同 Agent 不同规则键独立（latency 键不清除 dead 键）");
        assertEquals(AlertRule.AGENT_DEAD, notifier.sent.get(2).rule());
    }

    @Test
    void noNotifierFallbackQuietSafe() {
        AlertEvaluator evaluator = new AlertEvaluator(List.of(), Long.MAX_VALUE);

        assertDoesNotThrow(() -> {
            evaluator.evaluate(slowEntry("a1"), null);
            evaluator.evaluate(slowEntry("a1"), null);
        }, "无 notifier 的 log 兜底分支在静默期内静默跳过，不应抛异常");
    }

    @Test
    void defaultConstructorSuppressesRepeats() {
        RecordingNotifier notifier = new RecordingNotifier();
        AlertEvaluator evaluator = new AlertEvaluator(List.of(notifier));

        evaluator.evaluate(slowEntry("a1"), null);
        evaluator.evaluate(slowEntry("a1"), null);
        evaluator.evaluate(slowEntry("a1"), null);

        assertEquals(1, notifier.sent.size(), "生产构造器（默认 30 分钟静默期）同样抑制调度频率重复告警");
    }

    @Test
    void nullEntryNoOp() {
        AlertEvaluator evaluator = new AlertEvaluator(List.of(), Long.MAX_VALUE);
        assertDoesNotThrow(() -> evaluator.evaluate(null, null));
    }
}
