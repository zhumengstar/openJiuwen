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

package com.openjiuwen.edp.autoconfigure;

import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.config.SandboxFallbackPolicyResolver;
import com.openjiuwen.edp.config.SandboxFallbackProperties;
import com.openjiuwen.edp.lifecycle.EdpSandboxLifecycleHook;
import com.openjiuwen.edp.lifecycle.SandboxInitHook;
import com.openjiuwen.edp.lifecycle.SandboxShutdownHook;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 沙箱 Spring Auto-Configuration -- 条件注册沙箱相关 Bean。
 *
 * <p>仅在 {@code deep-agent.sandbox.enabled=true} 时生效。
 * 注册 SandboxInitHook 和 SandboxShutdownHook 的保底 Bean
 * （它们本身已有 @Component 注解，此处为 Spring Boot Auto-Configuration 规范保底）。</p>
 *
 * @since 2024-01-01
 *
 */

@AutoConfiguration
@EnableConfigurationProperties(SandboxConfig.class)
@ConditionalOnProperty(prefix = "deep-agent.sandbox", name = "enabled", havingValue = "true")
public class EdpaSandboxAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaSandboxAutoConfiguration.class);

    /**
     * Sandbox fallback policy.
     *
     * <p>启动期解析一次并固化为不可变策略，供 rail、SandboxInitHook 与装配链路消费；
     * 旧键兼容映射只存在于解析单点内部。</p>
     *
     * @param fallbackProperties 统一降级策略配置（sandbox.fallback.mode 载体）
     * @param sandboxConfig 沙箱配置（旧布尔开关 fallback-on-failure 载体）
     * @return 解析后的不可变降级策略
     */
    @Bean
    public SandboxFallbackPolicy sandboxFallbackPolicy(SandboxFallbackProperties fallbackProperties,
            SandboxConfig sandboxConfig) {
        SandboxFallbackPolicy policy = SandboxFallbackPolicyResolver.resolve(fallbackProperties, sandboxConfig);
        LOGGER.info("[EDP-SANDBOX] Sandbox fallback policy resolved: {}", policy);
        return policy;
    }

    /**
     * Sandbox workspace registry.
     *
     * <p>进程内单例：实例部署器注册表、sandbox↔instance 映射与归属 ThreadLocal，
     * 供 SandboxInitHook 资产注册、rail 前置检查与生命周期回调归属路由消费。</p>
     *
     * @return the result
     */
    @Bean
    @ConditionalOnMissingBean(SandboxWorkspaceRegistry.class)
    public SandboxWorkspaceRegistry sandboxWorkspaceRegistry() {
        return new SandboxWorkspaceRegistry();
    }

    /**
     * Edp sandbox lifecycle hook.
     *
     * <p>单例回调：after_create / after_recreate 定向重部署、after_delete 映射清理，
     * 通过 extraParams 注入 jiuwenbox provider。</p>
     *
     * @param workspaceRegistry 工作区注册表
     * @return the result
     */
    @Bean
    @ConditionalOnMissingBean(EdpSandboxLifecycleHook.class)
    public EdpSandboxLifecycleHook edpSandboxLifecycleHook(SandboxWorkspaceRegistry workspaceRegistry) {
        return new EdpSandboxLifecycleHook(workspaceRegistry);
    }

    /**
     * Sandbox init hook.
     *
     * @return the result
     */
    @Bean
    @ConditionalOnMissingBean(SandboxInitHook.class)
    public SandboxInitHook sandboxInitHook() {
        LOGGER.info("[EDP-SANDBOX] SandboxInitHook bean registered, sandbox enabled=true");
        return new SandboxInitHook();
    }

    /**
     * Sandbox shutdown hook.
     *
     * @return the result
     */
    @Bean
    @ConditionalOnMissingBean(SandboxShutdownHook.class)
    public SandboxShutdownHook sandboxShutdownHook() {
        LOGGER.info("[EDP-SANDBOX] SandboxShutdownHook bean registered");
        return new SandboxShutdownHook();
    }
}
