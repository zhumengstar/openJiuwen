/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "moa.orchestration.condition")
public record ConditionEvaluationProperties(@DefaultValue("30s") Duration timeout,
        @DefaultValue("1024") int maxTokens, @DefaultValue("65536") int maxInputCharacters,
        @DefaultValue("false") boolean thinkingEnabled) {
    public ConditionEvaluationProperties {
        if (timeout == null || timeout.toMillis() <= 0 || maxTokens <= 0 || maxInputCharacters <= 0) {
            throw new IllegalArgumentException("条件判断超时与输入输出预算必须为正数");
        }
    }
}
