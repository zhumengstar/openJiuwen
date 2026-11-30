/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 绑定任务编排、候选目录、路由和任务数分析配置。
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "moa.orchestration")
public record MoaOrchestrationProperties(@DefaultValue("classpath:candidates/empty.yaml") String candidatePack,
        @DefaultValue("moa-agent") String workspace,
        @DefaultValue("5s") Duration analysisTimeout,
        @DefaultValue("10s") Duration arbitrationTimeout,
        @DefaultValue("1024") int arbitrationMaxTokens,
        @DefaultValue("1024") int cardinalityMaxTokens,
        @DefaultValue("false") boolean arbitrationThinkingEnabled,
        @DefaultValue("false") boolean cardinalityThinkingEnabled,
        @DefaultValue("100") int maxIterations) {
    public MoaOrchestrationProperties {
        if (arbitrationMaxTokens <= 0 || cardinalityMaxTokens <= 0) {
            throw new IllegalArgumentException("仲裁与任务数输出 token 预算必须为正数");
        }
    }

}
