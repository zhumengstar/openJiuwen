/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * Webhook 告警通知器基类（企业微信/钉钉共用）。
 * 
 * <p>子类只需实现 {@link #buildPayload(Alert)} 构造各自 webhook 的 JSON 格式。
 * webhook URL 未配置（null/空）时 {@link #isEnabled()} 返 false，{@link #notify} 仅 log 不发请求。
 *
 * @author lead-agent
 * @since v1.0.0
 */
public abstract class WebhookAlertNotifier implements AlertNotifier {
    private static final Logger log = LoggerFactory.getLogger(WebhookAlertNotifier.class);

    /**
     * rest 字段。
     */
    protected final RestTemplate rest;

    /**
     * webhookUrl 字段。
     */
    protected final String webhookUrl;

    protected WebhookAlertNotifier(RestTemplate rest, String webhookUrl) {
        this.rest = rest;
        this.webhookUrl = webhookUrl;
    }

    /**
     * 子类构造各自 webhook 的 JSON payload（Map 或 String）。 
     *
     * @param alert 告警。
     * @return 返回构建负载的结果。
     */
    protected abstract Object buildPayload(Alert alert);

    @Override
    public boolean isEnabled() {
        return webhookUrl != null && !webhookUrl.isBlank();
    }

    @Override
    public void notify(Alert alert) {
        // 始终 log（无论是否配 webhook）
        log.warn("ALERT [{}] agent={}: {} (metric={})",
                alert.rule().getCode(), alert.agentId(), alert.message(), alert.metric());
        if (!isEnabled()) {
            return; // 未配 webhook，仅 log
        }
        try {
            Object payload = buildPayload(alert);
            rest.postForObject(webhookUrl, payload, String.class);
        } catch (RestClientException e) {
            // 边界兜底：webhook HTTP 推送失败（连接/超时/非 2xx/序列化），不阻断告警主流程
            log.error("Failed to send alert to webhook {}: {}", webhookUrl, e.getMessage());
        }
    }
}
