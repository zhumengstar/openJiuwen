/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.narration;

import com.moaagent.agent.interaction.narration.NarrationSettings;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 框架仅配置机制和资源预算，具体文案由业务 Provider 提供。
 *
 * @param enabled 是否启用，默认开启；可通过环境变量显式关闭
 * @param maxRequests 最大同时受管请求数
 * @param requestLifetime 请求播放资源回收上限
 * @since 0.1.0
 */
@ConfigurationProperties("moa.narration")
public record ProgressNarrationProperties(@DefaultValue("true") boolean enabled,
        @DefaultValue("256") int maxRequests,
        @DefaultValue("5m") Duration requestLifetime) {
    /**
     * 转换为核心播放配置。
     *
     * @return 已校验的核心配置
     */
    public NarrationSettings settings() {
        return new NarrationSettings(enabled, maxRequests, requestLifetime);
    }
}
