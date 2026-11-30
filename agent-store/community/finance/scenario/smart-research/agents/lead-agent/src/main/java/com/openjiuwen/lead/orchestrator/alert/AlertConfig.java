/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

/**
 * 告警装配（框架方案 §5.3）。
 * 
 * <p>从 application.yml 读 webhook URL，装配 WeComNotifier/DingTalkNotifier bean。
 * URL 未配置时不创建 bean（AlertEvaluator 的 notifiers 列表为空，仅 log）。
 * 
 * <p>配置项（application.yml）：
 * <pre>{@code
 * alert:
 *   wecom-webhook: https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=__YOUR_WECOM_WEBHOOK_KEY__
 *   dingtalk-webhook: https://oapi.dingtalk.com/robot/send?access_token=__YOUR_DINGTALK_ACCESS_TOKEN__
 * }</pre>
 *
 * @author lead-agent
 * @since v1.0.0
 */
@Configuration
public class AlertConfig {
    private static final Logger log = LoggerFactory.getLogger(AlertConfig.class);

    /** 告警通知用的 RestTemplate（与 LlmClient/HealthMonitor 一致，内部 new）。 */
    private final RestTemplate restTemplate = new RestTemplate();

    /**
     * 执行 weComNotifier 相关逻辑。
     *
     * @param url URL。
     * @return 返回处理结果。
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "alert.wecom-webhook")
    public WeComNotifier weComNotifier(@Value("${alert.wecom-webhook}") String url) {
        log.info("WeCom alert notifier enabled");
        return new WeComNotifier(restTemplate, url);
    }

    /**
     * 执行 dingTalkNotifier 相关逻辑。
     *
     * @param url URL。
     * @return 返回处理结果。
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "alert.dingtalk-webhook")
    public DingTalkNotifier dingTalkNotifier(@Value("${alert.dingtalk-webhook}") String url) {
        log.info("DingTalk alert notifier enabled");
        return new DingTalkNotifier(restTemplate, url);
    }
}
