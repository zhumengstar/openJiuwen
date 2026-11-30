/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.script;

import com.moaagent.agent.skill.environment.ScriptEnvironmentContext;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;

import org.springframework.core.env.Environment;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 每次执行时从 Spring Environment 读取本次授权的配置引用。
 *
 * @since 0.1.0
 */
public final class SpringScriptEnvironmentProvider implements ScriptEnvironmentProvider {
    private final Environment environment;

    public SpringScriptEnvironmentProvider(Environment environment) {
        this.environment = java.util.Objects.requireNonNull(environment);
    }

    @Override
    public Map<String, String> resolve(ScriptEnvironmentContext context) {
        Map<String, String> values = new LinkedHashMap<>();
        context.bindings().forEach((name, binding) -> {
            String value = environment.getProperty(binding.ref());
            if (value != null) {
                values.put(name, value);
            }
        });
        return Map.copyOf(values);
    }
}
