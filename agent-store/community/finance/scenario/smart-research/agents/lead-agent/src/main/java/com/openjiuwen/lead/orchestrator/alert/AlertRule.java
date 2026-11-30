/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

/**
 * 健康告警规则（框架方案 §5.3 告警规则）。
 * 
 * <p>四条规则 + 阈值：
 * <ul>
 *   <li>{@link #AGENT_DEAD} — Agent 状态变 dead（阻断性，立即告警）</li>
 *   <li>{@link #HIGH_CONCURRENCY} — 并发使用率 &gt; 80%（预警，建议扩容）<b>［A2A 时代遗留］</b></li>
 *   <li>{@link #HIGH_LATENCY} — 平均响应延迟 &gt; 30s（预警）<b>［A2A 时代遗留］</b></li>
 *   <li>{@link #HIGH_ERROR_RATE} — 任务错误率 &gt; 10%（告警，建议排查；需 totalCalls&gt;10 才评估，避免新 Agent 误报）<b>［A2A 时代遗留］</b></li>
 * </ul>
 * 
 * <p><b>［A2A 时代遗留］</b>三条指标型规则度量的是 lead→子智能体 <b>A2A 往返</b>与副本负载，
 * 只对 A2A（网络服务）智能体有意义；进程内 Agent（{@code internal://example.internal/…}）不经 A2A 往返，
 * 对其评估只会产生常驻僵尸告警。故 {@code AlertEvaluator} 只在 {@code !AgentEntry#isInProcess()}
 * 时评估这三条（2026-10-13：平台现役智能体全为进程内）。同源的 4 因子路由本身从未实现
 * （{@code trafficWeight}/{@code canaryTag} 全仓零消费点）。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public enum AlertRule {
    /** Agent 状态变 dead（阻断性）。 */
    AGENT_DEAD("agent_dead", "Agent 状态变为 dead，已自动摘除", true),
    /** 并发使用率 > 80%（预警）。 */
    HIGH_CONCURRENCY("high_concurrency", "Agent 并发使用率超过 80%，建议扩容", false),
    /** 平均响应延迟 > 30s（预警）。 */
    HIGH_LATENCY("high_latency", "Agent 平均响应延迟超过 30s", false),
    /** 任务错误率 > 10%（告警）。 */
    HIGH_ERROR_RATE("high_error_rate", "Agent 任务错误率超过 10%，建议排查", true);

    private final String code;
    private final String description;

    /** 是否阻断性（dead/错误率告警级别高）。 */
    private final boolean isBlocking;

    AlertRule(String code, String description, boolean isBlocking) {
        this.code = code;
        this.description = description;
        this.isBlocking = isBlocking;
    }

    public String getCode() {
        return code;
    }
    public String getDescription() {
        return description;
    }
    public boolean isBlocking() {
        return isBlocking;
    }

    // ===== 阈值常量（供 AlertEvaluator 评估用）=====

    /** 并发使用率告警阈值（loadRatio > 此值触发 HIGH_CONCURRENCY）。 */
    public static final double CONCURRENCY_THRESHOLD = 0.80;

    /** 平均延迟告警阈值（ms，> 此值触发 HIGH_LATENCY）。 */
    public static final long LATENCY_THRESHOLD_MS = 30_000L;

    /** 错误率告警阈值（错误率 > 此值触发 HIGH_ERROR_RATE）。 */
    public static final double ERROR_RATE_THRESHOLD = 0.10;

    /** 评估错误率的最小调用数（totalCalls <= 此值不评估，避免新 Agent 误报）。 */
    public static final long MIN_CALLS_FOR_ERROR_RATE = 10L;
}
