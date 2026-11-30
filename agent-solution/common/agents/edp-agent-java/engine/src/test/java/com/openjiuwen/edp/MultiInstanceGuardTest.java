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

package com.openjiuwen.edp;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.util.LinkedHashMap;

/**
 * T-08: 多实例启动守卫测试（FEAT-042 §4.2.2 edpaMultiInstanceGuard）.
 *
 * <p>验证 {@link EdpEngineConfiguration#edpaMultiInstanceGuard} 返回的
 * {@link SmartInitializingSingleton} 在所有单例 Bean 初始化完成后的兜底校验逻辑：
 * <ul>
 *     <li>instances 非空 + HostedAgentDefinitions 缺失 → 抛出
 *     IllegalStateException（含 EDPA_MULTI_INSTANCE_GUARD_VIOLATION）</li>
 *     <li>instances 非空 + HostedAgentDefinitions 已创建 → 正常通过</li>
 *     <li>instances 为空或 null（单实例模式）→ 跳过校验，不抛异常</li>
 *     <li>错误消息包含实例数量和修复指引文本</li>
 * </ul>
 *
 * <p>注：edpaMultiInstanceGuard 为包级可见方法，本测试置于 com.openjiuwen.edp 包以直接调用。</p>
 */
@DisplayName("T-08: 多实例启动守卫 — 条件失效与 runtime 缺失检测")
class MultiInstanceGuardTest {
    /** 无用户自定义 AgentHandler 时的 BeanFactory（返回空 bean 名称列表） */
    private final ListableBeanFactory emptyBeanFactory = createEmptyBeanFactory();

    // ===== 多实例 + definitions 缺失 → 违规 =====

    @Test
    @DisplayName("instances 非空 + HostedAgentDefinitions 为 null → 抛出 EDPA_MULTI_INSTANCE_GUARD_VIOLATION")
    void guard_instancesPresent_definitionsNull_throwsViolation() {
        EdpaSpringBootConfig config = createConfigWithInstances(2);
        ObjectProvider<HostedAgentDefinitions> provider = createProviderReturning(null);

        SmartInitializingSingleton guard = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(config, provider, emptyBeanFactory);

        assertThatThrownBy(guard::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EDPA_MULTI_INSTANCE_GUARD_VIOLATION");
    }

    // ===== 多实例 + definitions 已创建 → 正常 =====

    @Test
    @DisplayName("instances 非空 + HostedAgentDefinitions 已创建 → 守卫通过，无异常")
    void guard_instancesPresent_definitionsPresent_noException() {
        EdpaSpringBootConfig config = createConfigWithInstances(2);
        ObjectProvider<HostedAgentDefinitions> provider =
                createProviderReturning(mock(HostedAgentDefinitions.class));

        SmartInitializingSingleton guard = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(config, provider, emptyBeanFactory);

        assertThatCode(guard::afterSingletonsInstantiated)
                .doesNotThrowAnyException();
    }

    // ===== instances 为空 → 跳过校验 =====

    @Test
    @DisplayName("instances 为空 map → 跳过校验，无异常")
    void guard_instancesEmpty_noException() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setInstances(new LinkedHashMap<>());
        ObjectProvider<HostedAgentDefinitions> provider = createProviderReturning(null);

        SmartInitializingSingleton guard = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(config, provider, emptyBeanFactory);

        assertThatCode(guard::afterSingletonsInstantiated)
                .doesNotThrowAnyException();
    }

    // ===== instances 为 null → 跳过校验 =====

    @Test
    @DisplayName("instances 为 null（默认）→ 跳过校验，无异常")
    void guard_instancesNull_noException() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        // instances 默认为 null，不设置
        ObjectProvider<HostedAgentDefinitions> provider = createProviderReturning(null);

        SmartInitializingSingleton guard = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(config, provider, emptyBeanFactory);

        assertThatCode(guard::afterSingletonsInstantiated)
                .doesNotThrowAnyException();
    }

    // ===== 错误消息内容校验 =====

    @Test
    @DisplayName("违规消息包含实例数量（2 个实例 → 消息含 \"2\"）")
    void guard_errorMessage_containsInstanceCount() {
        EdpaSpringBootConfig config = createConfigWithInstances(2);
        ObjectProvider<HostedAgentDefinitions> provider = createProviderReturning(null);

        SmartInitializingSingleton guard = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(config, provider, emptyBeanFactory);

        assertThatThrownBy(guard::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2");
    }

    @Test
    @DisplayName("违规消息包含修复指引文本（HostedAgentDefinitions 和 classpath）")
    void guard_errorMessage_containsGuidanceText() {
        EdpaSpringBootConfig config = createConfigWithInstances(2);
        ObjectProvider<HostedAgentDefinitions> provider = createProviderReturning(null);

        SmartInitializingSingleton guard = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(config, provider, emptyBeanFactory);

        assertThatThrownBy(guard::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HostedAgentDefinitions")
                .hasMessageContaining("classpath");
    }

    // ===== 单实例模式 → 守卫不激活 =====

    @Test
    @DisplayName("单实例模式（instances 为空/null）+ HostedAgentDefinitions 为 null → 无异常")
    void guard_singleInstanceMode_definitionsNull_noException() {
        // instances 为 null（默认单实例模式）
        EdpaSpringBootConfig nullConfig = new EdpaSpringBootConfig();
        ObjectProvider<HostedAgentDefinitions> nullProvider = createProviderReturning(null);

        SmartInitializingSingleton guardNull = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(nullConfig, nullProvider, emptyBeanFactory);
        assertThatCode(guardNull::afterSingletonsInstantiated)
                .doesNotThrowAnyException();

        // instances 为空 map（同样视为单实例模式）
        EdpaSpringBootConfig emptyConfig = new EdpaSpringBootConfig();
        emptyConfig.setInstances(new LinkedHashMap<>());

        SmartInitializingSingleton guardEmpty = new EdpEngineConfiguration()
                .edpaMultiInstanceGuard(emptyConfig, nullProvider, emptyBeanFactory);
        assertThatCode(guardEmpty::afterSingletonsInstantiated)
                .doesNotThrowAnyException();
    }

    // ===== 辅助方法 =====

    private EdpaSpringBootConfig createConfigWithInstances(int count) {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            instances.put("instance-" + i, new InstanceConfig());
        }
        config.setInstances(instances);
        return config;
    }

    private ObjectProvider<HostedAgentDefinitions> createProviderReturning(HostedAgentDefinitions value) {
        // mock(ObjectProvider.class) 返回原始类型，赋值给参数化类型
        // ObjectProvider<HostedAgentDefinitions> 时产生 unchecked 警告
        @SuppressWarnings("unchecked")
        ObjectProvider<HostedAgentDefinitions> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    /**
     * 创建 mock ListableBeanFactory，getBeanNamesForType 返回空数组（模拟无用户自定义 AgentHandler 场景）.
     *
     * @return mock ListableBeanFactory 对象
     */
    private ListableBeanFactory createEmptyBeanFactory() {
        ListableBeanFactory bf = mock(ListableBeanFactory.class);
        when(bf.getBeanNamesForType(AgentHandler.class)).thenReturn(new String[0]);
        return bf;
    }
}
