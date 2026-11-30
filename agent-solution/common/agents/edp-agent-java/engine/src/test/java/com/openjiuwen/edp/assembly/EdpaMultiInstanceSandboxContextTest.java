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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.edp.assembly.EdpaMultiInstanceAssembler.SandboxAssemblyContext;
import com.openjiuwen.edp.config.DeepAgentProperties;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.handler.EdpaExtHandler;
import com.openjiuwen.edp.lifecycle.EdpSandboxLifecycleHook;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;
import com.openjiuwen.service.adapters.agentcore.external.DecoratingSandboxClient;
import com.openjiuwen.service.adapters.agentcore.external.DefaultAgentCoreSandboxClientFactory;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 多实例装配沙箱上下文透传单元测试。
 *
 * <p>验证 assemble 将统一降级策略、工作区注册表、生命周期回调与
 * per-instance 沙箱客户端透传到每实例的 EdpaInitParams。</p>
 */
class EdpaMultiInstanceSandboxContextTest {
    private EdpaSpringBootConfig createGlobalConfig() {
        EdpaSpringBootConfig config = new EdpaSpringBootConfig();
        config.setScenarioHome("scenarios/code");
        return config;
    }

    private DeepAgentProperties createGlobalDeepProps() {
        return new DeepAgentProperties();
    }

    private EdpaExtHandler.InitResult createMockInitResult() {
        EdpaExtHandler.InitResult initResult = mock(EdpaExtHandler.InitResult.class);
        com.openjiuwen.harness.deep_agent.DeepAgent mockDeepAgent =
                mock(com.openjiuwen.harness.deep_agent.DeepAgent.class);
        when(initResult.getDeepAgent()).thenReturn(mockDeepAgent);
        when(initResult.getAgentInstance()).thenReturn(new Object());
        when(mockDeepAgent.isInitialized()).thenReturn(true);
        return initResult;
    }

    private LinkedHashMap<String, InstanceConfig> singleInstance(String name) {
        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put(name, new InstanceConfig());
        return instances;
    }

    @Test
    void assemble_passesSandboxContextToInitParams() {
        SandboxFallbackPolicy policy = SandboxFallbackPolicy.LOCAL_EXECUTE;
        SandboxWorkspaceRegistry registry = new SandboxWorkspaceRegistry();
        EdpSandboxLifecycleHook hook = new EdpSandboxLifecycleHook(registry);
        EdpaExtHandler.InitResult initResult = createMockInitResult();
        AtomicReference<EdpaExtHandler.EdpaInitParams> captured = new AtomicReference<>();

        try (MockedStatic<EdpaExtHandler> mocked = mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any())).thenAnswer(invocation -> {
                captured.set(invocation.getArgument(0));
                return initResult;
            });

            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(createGlobalConfig(),
                    createGlobalDeepProps(), singleInstance("inst-a"), null,
                    new SandboxAssemblyContext(policy, registry, hook, null));

            assertEquals(1, results.size());
        }
        EdpaExtHandler.EdpaInitParams params = captured.get();
        assertNotNull(params);
        assertSame(policy, params.getFallbackPolicy());
        assertSame(registry, params.getWorkspaceRegistry());
        assertSame(hook, params.getLifecycleHook());
    }

    @Test
    void assemble_nullContextKeepsLegacyBehavior() {
        EdpaExtHandler.InitResult initResult = createMockInitResult();
        try (MockedStatic<EdpaExtHandler> mocked = mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any())).thenReturn(initResult);
            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(createGlobalConfig(),
                    createGlobalDeepProps(), singleInstance("inst-a"), null, null);
            assertEquals(1, results.size());
        }
    }

    @Test
    void sandboxAssemblyContext_holdsAllFields() {
        SandboxFallbackPolicy policy = SandboxFallbackPolicy.FAIL;
        SandboxWorkspaceRegistry registry = new SandboxWorkspaceRegistry();
        EdpSandboxLifecycleHook hook = new EdpSandboxLifecycleHook(registry);
        SandboxClient client = mock(SandboxClient.class);
        SandboxAssemblyContext context = new SandboxAssemblyContext(policy, registry, hook,
                name -> "inst-a".equals(name) ? client : null);
        assertSame(policy, context.fallbackPolicy());
        assertSame(registry, context.workspaceRegistry());
        assertSame(hook, context.lifecycleHook());
        assertSame(client, context.perInstanceClientProvider().apply("inst-a"));
        assertNull(context.perInstanceClientProvider().apply("other"));
        assertNotNull(context);
    }

    @Test
    void assemble_appliesPerInstanceClientProvider() {
        EdpaExtHandler.InitResult initResult = createMockInitResult();
        SandboxClient clientA = mock(SandboxClient.class);
        SandboxClient clientB = mock(SandboxClient.class);
        java.util.Map<String, EdpaExtHandler.EdpaInitParams> captured = new java.util.LinkedHashMap<>();

        LinkedHashMap<String, InstanceConfig> instances = new LinkedHashMap<>();
        instances.put("inst-a", new InstanceConfig());
        instances.put("inst-b", new InstanceConfig());

        try (MockedStatic<EdpaExtHandler> mocked = mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(any(), any())).thenAnswer(invocation -> {
                EdpaExtHandler.EdpaInitParams params = invocation.getArgument(0);
                captured.put(params.getAgentName(), params);
                return initResult;
            });

            SandboxAssemblyContext context = new SandboxAssemblyContext(null, null, null,
                    name -> "inst-a".equals(name) ? clientA : clientB);
            List<InstanceAssemblyResult> results = EdpaMultiInstanceAssembler.assemble(createGlobalConfig(),
                    createGlobalDeepProps(), instances, null, context);

            assertEquals(2, results.size());
        }
        assertSame(clientA, captured.get("inst-a").getDecoratedSandboxClient());
        assertSame(clientB, captured.get("inst-b").getDecoratedSandboxClient());
    }

    @Test
    void buildGovernedInstanceClient_derivesIsolationAndPolicyParams() {
        AgentCoreExternalProperties externalProps = new AgentCoreExternalProperties();
        AgentCoreExternalProperties.SandboxServer server = new AgentCoreExternalProperties.SandboxServer();
        server.setServerId("sbx-main");
        server.setServiceUrl("http://localhost:8321");
        server.setSandboxType("jiuwenbox");
        server.setIsolationKey("edp-sbx");
        externalProps.getSandbox().setEnabled(true);
        externalProps.getSandbox().setServers(List.of(server));
        DefaultAgentCoreSandboxClientFactory factory = new DefaultAgentCoreSandboxClientFactory(externalProps);

        SandboxConfig sandboxConfig = new SandboxConfig();
        sandboxConfig.setEnabled(true);
        sandboxConfig.setSkillDeployPath("/app/skills");
        SandboxWorkspaceRegistry registry = new SandboxWorkspaceRegistry();
        EdpSandboxLifecycleHook hook = new EdpSandboxLifecycleHook(registry);

        SandboxClient client = EdpaMultiInstanceAssembler.buildGovernedInstanceClient(
                factory, externalProps, sandboxConfig, hook, "inst-a");

        assertTrue(client instanceof DecoratingSandboxClient);
        SandboxGatewayConfig gatewayConfig = assertInstanceOf(DecoratingSandboxClient.class, client).getConfig();
        assertEquals("edp-sbx-inst-a", gatewayConfig.getIsolation().getCustomId());

        Map<String, Object> extraParams = gatewayConfig.getLauncherConfig().getExtraParams();
        assertEquals("append", extraParams.get("policy_mode"));
        assertEquals(Boolean.FALSE, extraParams.get("fallback_on_failure"));
        assertSame(hook, extraParams.get("lifecycle_hook"));
        Map<?, ?> policy = assertInstanceOf(Map.class, extraParams.get("policy"));
        Map<?, ?> filesystemPolicy = assertInstanceOf(Map.class, policy.get("filesystem_policy"));
        List<?> readWrite = assertInstanceOf(List.class, filesystemPolicy.get("read_write"));
        assertEquals(List.of("/app/skills/inst-a"), readWrite);
    }

    @Test
    void buildGovernedInstanceClient_defaultInstanceKeepsOriginalValues() {
        AgentCoreExternalProperties externalProps = new AgentCoreExternalProperties();
        AgentCoreExternalProperties.SandboxServer server = new AgentCoreExternalProperties.SandboxServer();
        server.setServerId("sbx-main");
        server.setServiceUrl("http://localhost:8321");
        server.setSandboxType("jiuwenbox");
        server.setIsolationKey("edp-sbx");
        externalProps.getSandbox().setEnabled(true);
        externalProps.getSandbox().setServers(List.of(server));
        DefaultAgentCoreSandboxClientFactory factory = new DefaultAgentCoreSandboxClientFactory(externalProps);

        SandboxConfig sandboxConfig = new SandboxConfig();
        sandboxConfig.setEnabled(true);
        sandboxConfig.setSkillDeployPath("/app/skills");

        SandboxClient client = EdpaMultiInstanceAssembler.buildGovernedInstanceClient(
                factory, externalProps, sandboxConfig, null,
                SandboxWorkspaceRegistry.DEFAULT_INSTANCE_NAME);

        assertTrue(client instanceof DecoratingSandboxClient);
        SandboxGatewayConfig gatewayConfig = assertInstanceOf(DecoratingSandboxClient.class, client).getConfig();
        assertEquals("edp-sbx", gatewayConfig.getIsolation().getCustomId());
        Map<String, Object> extraParams = gatewayConfig.getLauncherConfig().getExtraParams();
        Map<?, ?> policy = assertInstanceOf(Map.class, extraParams.get("policy"));
        Map<?, ?> filesystemPolicy = assertInstanceOf(Map.class, policy.get("filesystem_policy"));
        List<?> readWrite = assertInstanceOf(List.class, filesystemPolicy.get("read_write"));
        assertEquals(List.of("/app/skills"), readWrite);
    }
}
