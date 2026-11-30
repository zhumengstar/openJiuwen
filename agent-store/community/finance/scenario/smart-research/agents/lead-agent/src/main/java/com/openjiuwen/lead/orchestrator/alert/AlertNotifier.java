/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

/**
 * 告警通知器（框架方案 §5.3 告警 → 企业微信/钉钉）。
 * 
 * <p>实现示例：{@link WeComNotifier}（企业微信 webhook）/ {@link DingTalkNotifier}（钉钉 webhook）。
 * 通过 {@code application.yml} 配置 webhook URL，未配置时仅 log（不崩）。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public interface AlertNotifier {
    /**
     * 发送告警通知。
     *
     * @param alert 告警事件
     */
    void notify(Alert alert);

    /**
     * 此通知器是否已启用（webhook 已配置）。
     * 未启用时 HealthMonitor 跳过调用，仅 log。
     *
     * @return 返回布尔结果。
     */
    boolean isEnabled();
}
