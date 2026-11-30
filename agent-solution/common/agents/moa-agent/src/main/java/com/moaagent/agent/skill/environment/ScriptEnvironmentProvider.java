/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill.environment;

import java.util.Map;

/**
 * 按本次授权绑定解析环境变量值，支持替换配置或密钥来源。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface ScriptEnvironmentProvider {
    /**
     * 只解析当前阶段声明的配置引用，不暴露未授权的环境变量。
     *
     * @param context 本次调用及配置绑定上下文
     * @return 只解析当前阶段声明的配置引用，不暴露未授权的环境变量
     */
    Map<String, String> resolve(ScriptEnvironmentContext context);
}
