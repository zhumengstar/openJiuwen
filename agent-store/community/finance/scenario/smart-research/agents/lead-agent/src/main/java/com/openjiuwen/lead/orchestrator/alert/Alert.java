/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

/**
 * 告警事件（一次告警触发的数据）。
 *
 * @param rule 触发的规则
 * @param agentId Agent ID
 * @param agentName Agent 显示名（可空）
 * @param metric 触发时的指标值（如 loadRatio=0.85 / latencyMs=35000 / errorRate=0.15）
 * @param message 告警消息（人读）
 */
public record Alert(AlertRule rule, String agentId, String agentName, String metric, String message) {
}
