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

package com.openjiuwen.edp.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.ServiceProperties;
import com.openjiuwen.service.app.hosting.HostedAgentCardFactory;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 阶段二缺口 P2-8: runtime 硬约束冲突（ER-9）.
 *
 * <p>验证多实例模式下 runtime 硬约束 fail-fast 行为：
 * <ul>
 *     <li>{@code openjiuwen.service.agent-id} 非空 → 启动失败 IllegalStateException</li>
 *     <li>{@code openjiuwen.service.a2a.json-rpc-path} 非 /a2a → IllegalArgumentException</li>
 *     <li>json-rpc-path = /a2a 或 /a2a/ 时通过校验</li>
 * </ul>
 *
 * <p>对应验收项：ER-9 runtime 配置冲突 / P2-8 runtime 硬约束冲突 fail-fast。</p>
 */
@DisplayName("P2-8: runtime 硬约束冲突 — agent-id 非空 / jsonRpcPath 非 /a2a → fail-fast")
class RuntimeHardConstraintTest {
    // ===== jsonRpcPath 硬约束 =====
    @Test
    @DisplayName("HostedAgentCardFactory jsonRpcPath=/custom → IllegalArgumentException")
    void jsonRpcPathNotA2a_throwsIllegalArgument() {
        A2AProperties properties = new A2AProperties();
        properties.setJsonRpcPath("/custom");
        assertThatThrownBy(() -> new HostedAgentCardFactory(createDefinitions(), properties, new ServiceProperties()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("json-rpc-path")
                .hasMessageContaining("/a2a");
    }

    @Test
    @DisplayName("HostedAgentCardFactory jsonRpcPath=null → IllegalArgumentException")
    void jsonRpcPathNull_throwsIllegalArgument() {
        A2AProperties properties = new A2AProperties();
        properties.setJsonRpcPath(null);
        assertThatThrownBy(() -> new HostedAgentCardFactory(createDefinitions(), properties, new ServiceProperties()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("json-rpc-path");
    }

    @Test
    @DisplayName("HostedAgentCardFactory jsonRpcPath=/a2a → 通过校验")
    void jsonRpcPathA2a_passes() {
        A2AProperties properties = new A2AProperties();
        properties.setJsonRpcPath("/a2a");
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        assertThat(factory).isNotNull();
    }

    @Test
    @DisplayName("HostedAgentCardFactory jsonRpcPath=/a2a/ → 通过校验")
    void jsonRpcPathA2aWithSlash_passes() {
        A2AProperties properties = new A2AProperties();
        properties.setJsonRpcPath("/a2a/");
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        assertThat(factory).isNotNull();
    }

    @Test
    @DisplayName("HostedAgentCardFactory jsonRpcPath 默认值 /a2a → 通过校验")
    void jsonRpcPathDefault_passes() {
        A2AProperties properties = new A2AProperties();
        // 默认值为 "/a2a"
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        assertThat(factory).isNotNull();
    }

    // ===== agent-id 硬约束 =====

    @Test
    @DisplayName("HostedRuntimeAutoConfiguration agent-id 非空 → IllegalStateException")
    void agentIdNonBlank_throwsIllegalState() {
        ServiceProperties serviceProperties = new ServiceProperties();
        serviceProperties.setAgentId("conflicting-agent-id");

        HostedRuntimeAutoConfiguration config = new HostedRuntimeAutoConfiguration();
        // environment 字段不会被使用，因为 agent-id 检查在 Binder.get 之前
        assertThatThrownBy(() -> config.hostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), serviceProperties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("agent-id")
                .hasMessageContaining("conflicts");
    }

    @Test
    @DisplayName("HostedRuntimeAutoConfiguration agent-id 为空白 → 通过 agent-id 检查")
    void agentIdBlank_passesAgentIdCheck() throws NoSuchFieldException, IllegalAccessException {
        ServiceProperties serviceProperties = new ServiceProperties();
        serviceProperties.setAgentId("   ");
        // agent-id 为空白，不会触发 agent-id 冲突检查
        // 但需要设置 environment 字段以通过后续 Binder.get 调用
        HostedRuntimeAutoConfiguration config = new HostedRuntimeAutoConfiguration();
        java.lang.reflect.Field envField = HostedRuntimeAutoConfiguration.class.getDeclaredField("environment");
        envField.setAccessible(true);
        org.springframework.mock.env.MockEnvironment mockEnv = new org.springframework.mock.env.MockEnvironment();
        envField.set(config, mockEnv);

        // agent-id 为空白，通过检查后继续创建 HostedAgentCardFactory
        HostedAgentCardFactory factory = config.hostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), serviceProperties);
        assertThat(factory).isNotNull();
    }

    @Test
    @DisplayName("HostedRuntimeAutoConfiguration agent-id 为 null → 通过 agent-id 检查")
    void agentIdNull_passesAgentIdCheck() throws NoSuchFieldException, IllegalAccessException {
        ServiceProperties serviceProperties = new ServiceProperties();
        // agent-id 默认为 null

        HostedRuntimeAutoConfiguration config = new HostedRuntimeAutoConfiguration();
        java.lang.reflect.Field envField = HostedRuntimeAutoConfiguration.class.getDeclaredField("environment");
        envField.setAccessible(true);
        envField.set(config, new org.springframework.mock.env.MockEnvironment());

        HostedAgentCardFactory factory = config.hostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), serviceProperties);
        assertThat(factory).isNotNull();
    }

    private HostedAgentDefinitions createDefinitions() {
        return HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .add("beta", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();
    }
}
