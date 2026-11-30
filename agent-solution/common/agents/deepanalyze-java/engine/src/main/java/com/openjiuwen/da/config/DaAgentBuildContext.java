/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * 宿主构建期上下文：装配器/注入器与 DeepAgentConfig 构建之间的数据通道。
 *
 * <p>由 DaEngineConfiguration 在构建 DeepAgentConfig 前创建并提供给各注入器；
 * 注入器经 {@link #addRail(Object)} 登记宿主 Rail（压缩线），
 * 或经 {@link #getConfigBuilder()} 直写配置字段（系统线 systemPrompt）。</p>
 *
 * @since 0.1.1
 */
public class DaAgentBuildContext {
    private final DeepAgentConfig.DeepAgentConfigBuilder configBuilder;
    private final List<Object> additionalRails = new ArrayList<>();

    /**
     * 构造构建期上下文。
     *
     * @param configBuilder DeepAgentConfig 构建器（宿主自持，不得为 null）
     */
    public DaAgentBuildContext(DeepAgentConfig.DeepAgentConfigBuilder configBuilder) {
        if (configBuilder == null) {
            throw new IllegalArgumentException("configBuilder must not be null");
        }
        this.configBuilder = configBuilder;
    }

    /**
     * 获取 DeepAgentConfig 构建器。
     *
     * @return 构建器实例
     */
    public DeepAgentConfig.DeepAgentConfigBuilder getConfigBuilder() {
        return configBuilder;
    }

    /**
     * 登记一个宿主 Rail（构建 DeepAgentConfig 时并入 rails 列表）。
     *
     * @param rail Rail 实例（DeepAgentRail 等 core 可识别类型）
     */
    public void addRail(Object rail) {
        if (rail == null) {
            throw new IllegalArgumentException("rail must not be null");
        }
        additionalRails.add(rail);
    }

    /**
     * 获取已登记的宿主 Rail 列表（只读副本）。
     *
     * @return Rail 列表副本
     */
    public List<Object> getAdditionalRails() {
        return List.copyOf(additionalRails);
    }
}
