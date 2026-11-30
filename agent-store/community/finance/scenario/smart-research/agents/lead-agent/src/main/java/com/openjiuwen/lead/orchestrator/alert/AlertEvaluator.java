/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import com.openjiuwen.lead.orchestrator.RegistryService.AgentEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 告警评估器（框架方案 §5.3）。
 * 
 * <p>评估 Agent 当前状态/指标是否触发 {@link AlertRule} 四条规则。
 * 由 HealthMonitor.scanHeartbeats（每 5s 对 online Agent）与 McpHealthMonitor（每 30s 对掉线 MCP）周期调用，
 * 触发的 Alert 经 {@link AlertNotifier} 发送。
 * 
 * <p>防抖（时间窗）：同一 Agent 同一规则在静默期（{@link #DEFAULT_QUIET_PERIOD_MS}，默认 30 分钟）内
 * 不重复告警。调用方按调度频率全量评估、并非状态变化时才调——无时间窗时同一告警按 5s/30s 调度频率
 * 重复刷日志（live 实证 2026-10-08：无 notifier 配置时 lead-agent.log 一日 2000+ 行同文 WARN）。
 * 指标回落不清键：静默期过后若仍超阈值会再告警（长事故获得周期性提醒，MCP「死→活→再死」不漏报）。
 *
 * @author lead-agent
 * @since v1.0.0
 */
@Component
public class AlertEvaluator {
    /** 防抖静默期默认值：同一 Agent 同一规则两次告警的最小间隔（30 分钟）。 */
    static final long DEFAULT_QUIET_PERIOD_MS = 30 * 60 * 1000L;
    private static final Logger log = LoggerFactory.getLogger(AlertEvaluator.class);

    private final List<AlertNotifier> notifiers;
    private final long quietPeriodMs;

    /** (agentId|ruleCode) → 上次告警时刻，静默期判定用。 */
    private final ConcurrentMap<String, Long> lastAlertAt = new ConcurrentHashMap<>();

    /**
     * Spring 注入入口：多构造器时必须显式标注（否则容器只找无参构造器，
     *  BeanInstantiationException 崩启动——2026-10-08 部署回滚 live 实锤，见 AlertEvaluatorSpringWiringTest）。 
     *
     * @param notifiers 通知器列表。
     */
    @Autowired
    public AlertEvaluator(List<AlertNotifier> notifiers) {
        this(notifiers, DEFAULT_QUIET_PERIOD_MS);
    }

    /**
     * 包级 = 纯函数直测锚：注入静默期（测试用 0 = 不抑制 / Long.MAX_VALUE = 必抑制，免时钟注入与睡眠）。 
     *
     * @param notifiers 通知器列表。
     * @param quietPeriodMs 静默周期毫秒。
     */
    AlertEvaluator(List<AlertNotifier> notifiers, long quietPeriodMs) {
        this.notifiers = notifiers == null ? List.of() : notifiers;
        this.quietPeriodMs = quietPeriodMs;
    }

    /**
     * 评估单个 Agent 是否触发告警（全规则）。
     *
     * @param entry Agent 注册条目（含 status/loadRatio/avgLatencyMs/totalCalls/successCalls）
     * @param displayName Agent 显示名（可空，取 entry.agentId 兜底）
     */
    public void evaluate(AgentEntry entry, String displayName) {
        if (entry == null) {
            return;
        }
        String name = displayName == null || displayName.isBlank() ? entry.getAgentId() : displayName;
        for (Alert alert : collectAlerts(entry, name)) {
            String key = alert.agentId() + "|" + alert.rule().getCode();
            Long prev = lastAlertAt.get(key);
            long now = System.currentTimeMillis();
            if (prev != null && now - prev < quietPeriodMs) {
                // 静默期内抑制：调度频率的重复评估在此收敛为一次
                log.debug("ALERT [{}] agent={} suppressed within quiet period ({}ms since last)",
                        alert.rule().getCode(), alert.agentId(), now - prev);
                continue;
            }
            lastAlertAt.put(key, now);
            dispatch(alert);
        }
    }

    /**
     * 评估所有规则，返回触发的 Alert 列表。 
     *
     * @param e 异常。
     * @param name 名称。
     * @return 返回处理结果。
     */
    private List<Alert> collectAlerts(AgentEntry e, String name) {
        List<Alert> alerts = new ArrayList<>();

        // AGENT_DEAD：状态变 dead
        if ("dead".equals(e.getStatus())) {
            alerts.add(new Alert(AlertRule.AGENT_DEAD, e.getAgentId(), name,
                    "status=dead", AlertRule.AGENT_DEAD.getDescription()));
        }

        // ── 以下三条为 A2A 时代的「指标型」规则：度量的是 lead→子智能体 A2A 往返与副本负载，
        //    只对 A2A（网络服务）智能体有意义。进程内 Agent（internal://example.internal/…）不经 A2A 往返，
        //    这些统计对其无意义（若注册表内智能体全为进程内 Agent，此前会持续产生常驻僵尸告警）。
        //    全部为进程内 Agent 时本段整体不产出告警，即「无 A2A 智能体则不再监控告警」。
        if (!e.isInProcess()) {
            // HIGH_CONCURRENCY：并发使用率 > 80%
            if (e.getLoadRatio() > AlertRule.CONCURRENCY_THRESHOLD) {
                alerts.add(new Alert(AlertRule.HIGH_CONCURRENCY, e.getAgentId(), name,
                        String.format("loadRatio=%.2f", e.getLoadRatio()),
                        AlertRule.HIGH_CONCURRENCY.getDescription()));
            }

            // HIGH_LATENCY：平均延迟 > 30s
            if (e.getAvgLatencyMs() > AlertRule.LATENCY_THRESHOLD_MS) {
                alerts.add(new Alert(AlertRule.HIGH_LATENCY, e.getAgentId(), name,
                        "avgLatencyMs=" + e.getAvgLatencyMs(),
                        AlertRule.HIGH_LATENCY.getDescription()));
            }

            // HIGH_ERROR_RATE：错误率 > 10%（且 totalCalls > 10 才评估，避免新 Agent 误报）
            if (e.getTotalCalls() > AlertRule.MIN_CALLS_FOR_ERROR_RATE) {
                double errorRate = 1.0 - e.successRate();
                if (errorRate > AlertRule.ERROR_RATE_THRESHOLD) {
                    alerts.add(new Alert(AlertRule.HIGH_ERROR_RATE, e.getAgentId(), name,
                            String.format(Locale.ROOT, "errorRate=%.2f (%d/%d calls failed)",
                                    errorRate, e.getTotalCalls() - e.getSuccessCalls(), e.getTotalCalls()),
                            AlertRule.HIGH_ERROR_RATE.getDescription()));
                }
            }
        }

        return alerts;
    }

    /**
     * 分发 Alert 到所有已启用的通知器。 
     *
     * @param alert 告警。
     */
    private void dispatch(Alert alert) {
        if (notifiers.isEmpty()) {
            // 无通知器 bean 时仍 log（AlertNotifier 实现自己也会 log，这里兜底）
            log.warn("ALERT [{}] agent={}: {} (metric={}) [no notifier configured]",
                    alert.rule().getCode(), alert.agentId(), alert.message(), alert.metric());
            return;
        }
        for (AlertNotifier n : notifiers) {
            try {
                n.notify(alert);
            } catch (RestClientException e) {
                // 边界兜底：通知器 webhook 推送失败，单个通知器失败不阻断其余通知器
                log.error("Notifier {} failed: {}", n.getClass().getSimpleName(), e.getMessage());
            }
        }
    }
}
