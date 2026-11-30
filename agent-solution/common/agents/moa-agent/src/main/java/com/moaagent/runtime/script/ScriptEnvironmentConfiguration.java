/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.script;

import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * 在 Skill 启用且业务未提供实现时注册默认环境配置提供器。
 *
 * @since 0.1.0
 */
@AutoConfiguration
@ConditionalOnProperty(name = "moa.skill-agent.enabled", havingValue = "true")
public class ScriptEnvironmentConfiguration {
    @Bean
    @ConditionalOnMissingBean(ScriptEnvironmentProvider.class)
    ScriptEnvironmentProvider scriptEnvironmentProvider(Environment environment) {
        return new SpringScriptEnvironmentProvider(environment);
    }
}
