/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import org.springframework.web.client.RestTemplate;

import java.util.Map;

/**
 * 钉钉群机器人告警通知器。
 * 
 * <p>webhook URL 格式：{@code https://oapi.dingtalk.com/robot/send?access_token=__YOUR_DINGTALK_ACCESS_TOKEN__}。
 * 配置项：{@code alert.dingtalk-webhook}（application.yml）。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public class DingTalkNotifier extends WebhookAlertNotifier {
    public DingTalkNotifier(RestTemplate rest, String webhookUrl) {
        super(rest, webhookUrl);
    }

    @Override
    protected Object buildPayload(Alert alert) {
        // 钉钉 markdown 消息格式
        String title = "框架健康告警: " + alert.rule().getCode();
        String text = String.format(
                "#### ⚠️ 框架健康告警\n\n**规则**: %s\n\n**Agent**: %s\n\n**指标**: %s\n\n**详情**: %s",
                alert.rule().getCode(),
                alert.agentId(),
                alert.metric(),
                alert.message());
        return Map.of("msgtype", "markdown", "markdown", Map.of("title", title, "text", text));
    }
}
