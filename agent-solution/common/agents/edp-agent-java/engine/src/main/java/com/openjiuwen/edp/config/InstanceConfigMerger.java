/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.config;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 全局/实例二级继承合并器（设计文档 §4.1.2）.
 *
 * <p>将全局配置与实例配置合并，产生实例级生效配置 {@link MergedConfig}。</p>
 *
 * <p>继承语义（设计文档 §3）：</p>
 * <ul>
 *     <li>scenario/workspace：完全覆盖——实例声明即生效，未声明取全局（workspace 未声明时推导 {@code workspaces/<实例名>}）</li>
 *     <li>backend/model：字段级合并——逐字段回退全局（全局默认值从 {@link DeepAgentProperties} 读取，不读 EdpaSpringBootConfig.backend）</li>
 *     <li>versatile/mcpsse/sandbox/inputSecurity：直接共享全局对象引用（浅共享）</li>
 * </ul>
 *
 * @since 2026-01-01
 */
public final class InstanceConfigMerger {
    /** BackendConfig 默认值常量（避免每次合并时创建临时对象） */
    private static final EdpaSpringBootConfig.BackendConfig DEFAULT_BACKEND = new EdpaSpringBootConfig.BackendConfig();

    private InstanceConfigMerger() {
    }

    /**
     * 合并全局配置与实例配置，返回合并后的配置副本。
     *
     * @param globalConfig    全局 EdpaSpringBootConfig
     * @param globalDeepProps 全局 DeepAgentProperties（backend/model 主绑定目标）
     * @param instanceName    实例名
     * @param instanceConfig  实例声明配置（可为 null）
     * @return 合并后的 MergedConfig
     */
    public static MergedConfig merge(EdpaSpringBootConfig globalConfig, DeepAgentProperties globalDeepProps,
            String instanceName, InstanceConfig instanceConfig) {
        // 1. 合并 EdpaSpringBootConfig（scenario/maxIterations 覆盖，其余浅共享全局）
        EdpaSpringBootConfig mergedConfig = new EdpaSpringBootConfig();
        mergedConfig.setScenarioHome(
                instanceConfig != null && instanceConfig.hasScenario()
                        ? instanceConfig.getScenario() : globalConfig.getScenarioHome());
        mergedConfig.setVersatile(globalConfig.getVersatile());
        mergedConfig.setMcpsse(globalConfig.getMcpsse());
        mergedConfig.setSandbox(globalConfig.getSandbox());
        mergedConfig.setBackend(globalConfig.getBackend()); // 兼容字段，不作为合并来源
        mergedConfig.setInputSecurity(globalConfig.getInputSecurity());
        mergedConfig.setMaxIterations(
                instanceConfig != null && instanceConfig.hasMaxIterations()
                        ? instanceConfig.getMaxIterations() : globalConfig.getMaxIterations());
        mergedConfig.setInstances(globalConfig.getInstances());

        // 2. 合并 DeepAgentProperties（backend/model 字段级合并）
        DeepAgentProperties mergedProps = new DeepAgentProperties();
        mergedProps.setBackend(mergeBackend(
                globalDeepProps != null ? globalDeepProps.getBackend() : null,
                instanceConfig != null ? instanceConfig.getBackend() : null));
        mergedProps.setModel(mergeModel(
                globalDeepProps != null ? globalDeepProps.getModel() : null,
                instanceConfig != null ? instanceConfig.getModel() : null));

        // 3. 工作空间路径（设计文档 §5.3）
        String workspacePath;
        if (instanceConfig != null && instanceConfig.hasWorkspace()) {
            String rawPath = instanceConfig.getWorkspace();
            Path normalized = Paths.get(rawPath).normalize();
            String normalizedPath = normalized.toString().replace('\\', '/');
            if (normalizedPath.contains("..")) {
                throw new IllegalArgumentException(
                        "EDPA_INSTANCE_WORKSPACE_INVALID: 实例 workspace 路径包含非法的目录遍历: " + rawPath);
            }
            workspacePath = normalizedPath;
        } else {
            workspacePath = Paths.get("workspaces", instanceName).toString().replace('\\', '/');
        }

        return new MergedConfig(mergedConfig, mergedProps, workspacePath);
    }

    /**
     * 字段级合并 BackendConfig。
     * <p>逐字段回退：实例的非默认值覆盖全局，默认值（构造器初始值）表示"未声明"。</p>
     *
     * @param global   全局 BackendConfig（可为 null）
     * @param instance 实例 BackendConfig（可为 null）
     * @return 合并后的 BackendConfig
     */
    private static EdpaSpringBootConfig.BackendConfig mergeBackend(
            EdpaSpringBootConfig.BackendConfig global, EdpaSpringBootConfig.BackendConfig instance) {
        if (instance == null) {
            return global;
        }
        if (global == null) {
            return instance;
        }

        EdpaSpringBootConfig.BackendConfig merged = new EdpaSpringBootConfig.BackendConfig();
        // 全局值打底
        merged.setClientProvider(global.getClientProvider());
        merged.setApiKey(global.getApiKey());
        merged.setApiBase(global.getApiBase());
        merged.setTimeout(global.getTimeout());
        merged.setMaxRetries(global.getMaxRetries());
        merged.setLlmRetryMax(global.getLlmRetryMax());
        merged.setLlmRetryBackoffBase(global.getLlmRetryBackoffBase());
        merged.setVerifySsl(global.isVerifySsl());
        merged.setSslCert(global.getSslCert());
        merged.setClientId(global.getClientId());
        merged.setHeaders(global.getHeaders());

        // 实例非默认值覆盖（默认值 = DEFAULT_BACKEND 的构造器初始值）
        applyInstanceBackendOverrides(merged, instance);
        return merged;
    }

    /**
     * Apply instance-level overrides on top of global defaults.
     *
     * @param merged   the merged config pre-populated with global values
     * @param instance the instance-level config (non-null)
     */
    private static void applyInstanceBackendOverrides(
            EdpaSpringBootConfig.BackendConfig merged,
            EdpaSpringBootConfig.BackendConfig instance) {
        if (instance.getClientProvider() != null) {
            merged.setClientProvider(instance.getClientProvider());
        }
        if (instance.getApiKey() != null) {
            merged.setApiKey(instance.getApiKey());
        }
        if (instance.getApiBase() != null) {
            merged.setApiBase(instance.getApiBase());
        }
        if (Double.compare(instance.getTimeout(), DEFAULT_BACKEND.getTimeout()) != 0) {
            merged.setTimeout(instance.getTimeout());
        }
        if (instance.getMaxRetries() != DEFAULT_BACKEND.getMaxRetries()) {
            merged.setMaxRetries(instance.getMaxRetries());
        }
        if (instance.getLlmRetryMax() != DEFAULT_BACKEND.getLlmRetryMax()) {
            merged.setLlmRetryMax(instance.getLlmRetryMax());
        }
        if (Double.compare(instance.getLlmRetryBackoffBase(), DEFAULT_BACKEND.getLlmRetryBackoffBase()) != 0) {
            merged.setLlmRetryBackoffBase(instance.getLlmRetryBackoffBase());
        }
        if (instance.isVerifySsl() != DEFAULT_BACKEND.isVerifySsl()) {
            merged.setVerifySsl(instance.isVerifySsl());
        }
        if (instance.getSslCert() != null) {
            merged.setSslCert(instance.getSslCert());
        }
        if (instance.getClientId() != null) {
            merged.setClientId(instance.getClientId());
        }
        if (instance.getHeaders() != null && !instance.getHeaders().isEmpty()) {
            merged.setHeaders(instance.getHeaders());
        }
    }

    /**
     * 字段级合并 ModelConfig。
     * <p>逐字段回退：实例的非 null 值覆盖全局。</p>
     *
     * @param global   全局 ModelConfig（可为 null）
     * @param instance 实例 ModelConfig（可为 null）
     * @return 合并后的 ModelConfig
     */
    private static EdpaSpringBootConfig.ModelConfig mergeModel(
            EdpaSpringBootConfig.ModelConfig global, EdpaSpringBootConfig.ModelConfig instance) {
        if (instance == null) {
            return global;
        }
        if (global == null) {
            return instance;
        }

        EdpaSpringBootConfig.ModelConfig merged = new EdpaSpringBootConfig.ModelConfig();
        merged.setModel(instance.getModel() != null ? instance.getModel() : global.getModel());
        merged.setThinking(instance.getThinking() != null ? instance.getThinking() : global.getThinking());
        return merged;
    }

    /**
     * 合并后配置容器（不可变值对象）。
     */
    public static final class MergedConfig {
        private final EdpaSpringBootConfig config;
        private final DeepAgentProperties deepProps;
        private final String workspacePath;

        /**
         * 构造合并后配置。
         *
         * @param config 合并后 EdpaSpringBootConfig
         * @param deepProps 合并后 DeepAgentProperties
         * @param workspacePath 实例工作空间路径
         */
        public MergedConfig(EdpaSpringBootConfig config, DeepAgentProperties deepProps, String workspacePath) {
            this.config = config;
            this.deepProps = deepProps;
            this.workspacePath = workspacePath;
        }

        /**
         * Gets the config.
         *
         * @return the result
         */
        public EdpaSpringBootConfig getConfig() {
            return config;
        }

        /**
         * Gets the deepProps.
         *
         * @return the result
         */
        public DeepAgentProperties getDeepProps() {
            return deepProps;
        }

        /**
         * Gets the workspacePath.
         *
         * @return the result
         */
        public String getWorkspacePath() {
            return workspacePath;
        }
    }
}
