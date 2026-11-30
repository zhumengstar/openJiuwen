/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import org.springframework.web.client.RestTemplate;

import java.util.Map;

/**
 * 企业微信群机器人告警通知器。
 * 
 * <p>webhook URL 格式：{@code https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=__YOUR_WECOM_WEBHOOK_KEY__}。
 * 配置项：{@code alert.wecom-webhook}（application.yml）。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public class WeComNotifier extends WebhookAlertNotifier {
    public WeComNotifier(RestTemplate rest, String webhookUrl) {
        super(rest, webhookUrl);
    }

    @Override
    protected Object buildPayload(Alert alert) {
        // 企业微信 markdown 消息格式
        String content = String.format(
                "## ⚠️ 框架健康告警\n**规则**: %s\n**Agent**: %s\n**指标**: %s\n**详情**: %s",
                alert.rule().getCode(),
                alert.agentId(),
                alert.metric(),
                alert.message());
        return Map.of("msgtype", "markdown", "markdown", Map.of("content", content));
    }
}
