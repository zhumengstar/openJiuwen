/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize.logging;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * 日志脱敏自动装配。
 *
 * <p>禁用方式：{@code logging.desensitize.enabled=false}
 *
 * @since 2026-09-18
 */
@AutoConfiguration
@ConditionalOnProperty(name = "logging.desensitize.enabled", havingValue = "true", matchIfMissing = true)
public class LogDesensitizeAutoConfiguration {
    /**
     * 注册默认脱敏策略。用户自行注册 {@link LogDesensitizeStrategy} 类型的 Bean 后，
     * 本默认实现自动退出。
     *
     * @return 默认的正则脱敏策略
     */
    @Bean
    @ConditionalOnMissingBean(LogDesensitizeStrategy.class)
    public LogDesensitizeStrategy customerLogDesensitizeStrategy() {
        return new CustomerLogDesensitizeStrategy();
    }

    /**
     * 注册脱敏初始化器，在 Spring 上下文刷新后完成 logback appender 包装。
     *
     * @param strategy 容器中的脱敏策略（用户自定义或默认实现）
     * @return 脱敏初始化器
     */
    @Bean
    public LogDesensitizeInitializer logDesensitizeInitializer(LogDesensitizeStrategy strategy) {
        return new LogDesensitizeInitializer(strategy);
    }
}
