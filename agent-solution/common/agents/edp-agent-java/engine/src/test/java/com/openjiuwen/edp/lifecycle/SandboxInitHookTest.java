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

package com.openjiuwen.edp.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.sandbox.ContainerManager;
import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.extensions.sys_operation.sandbox.providers.jiuwenbox.SandboxOperationException;
import com.openjiuwen.service.spec.lifecycle.AgentLifecycleContext;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.util.Map;

/**
 * 沙箱初始化钩子单元测试。
 *
 * <p>验证生命周期回调与 fallback 开关在 extraParams 内部注入（governed 路径
 * 整体替换 delegate extraParams 时依然生效），以及 gateway params 不再携带
 * 错位的 fallback_on_failure 键。</p>
 */
class SandboxInitHookTest {
    private static final String DEPLOY_PATH = "/app/skills";

    private final SandboxWorkspaceRegistry registry = new SandboxWorkspaceRegistry();

    private final SandboxInitHook hook = new SandboxInitHook();

    private final EdpSandboxLifecycleHook lifecycleHook = new EdpSandboxLifecycleHook(registry);

    private Map<String, Object> invokeExtraParams(String skillDeployPath) throws Exception {
        ReflectionTestUtils.setField(hook, "sandboxLifecycleHook", lifecycleHook);
        Method method = SandboxInitHook.class.getDeclaredMethod("buildSandboxPolicyExtraParams", String.class);
        method.setAccessible(true);
        Object result = method.invoke(hook, skillDeployPath);
        return assertInstanceOf(Map.class, result);
    }

    @Test
    void extraParams_containLifecycleHookAndFallbackDisabled() throws Exception {
        Map<String, Object> params = invokeExtraParams(DEPLOY_PATH);
        assertSame(lifecycleHook, params.get("lifecycle_hook"));
        assertEquals(Boolean.FALSE, params.get("fallback_on_failure"));
        assertNotNull(params.get("policy"));
        assertEquals("append", params.get("policy_mode"));
    }

    @Test
    void gatewayParams_doNotCarryFallbackOnFailure() throws Exception {
        ReflectionTestUtils.setField(hook, "sandboxLifecycleHook", lifecycleHook);
        SandboxConfig config = new SandboxConfig();
        config.setServiceUrl("http://jiuwenbox:8080");
        config.setSkillDeployPath(DEPLOY_PATH);
        Method method = SandboxInitHook.class.getDeclaredMethod("buildGatewayConfig", SandboxConfig.class,
                String.class, String.class);
        method.setAccessible(true);
        Object result = method.invoke(hook, config, "http://jiuwenbox:8080", null);
        SandboxGatewayConfig gatewayConfig = assertInstanceOf(SandboxGatewayConfig.class, result);
        Map<String, Object> params = assertInstanceOf(Map.class, gatewayConfig.getParams());
        assertFalse(params.containsKey("fallback_on_failure"));
        assertTrue(params.containsKey("root_path"));
    }

    @Test
    void gatewayParams_namedInstanceDerivesIsolationAndPath() throws Exception {
        ReflectionTestUtils.setField(hook, "sandboxLifecycleHook", lifecycleHook);
        SandboxConfig config = new SandboxConfig();
        config.setServiceUrl("http://jiuwenbox:8080");
        config.setSkillDeployPath(DEPLOY_PATH);
        config.setSandboxIdPrefix("edp");
        Method method = SandboxInitHook.class.getDeclaredMethod("buildGatewayConfig", SandboxConfig.class,
                String.class, String.class);
        method.setAccessible(true);
        SandboxGatewayConfig gatewayConfig = assertInstanceOf(SandboxGatewayConfig.class,
                method.invoke(hook, config, "http://jiuwenbox:8080", "inst-a"));
        assertEquals("edp-inst-a", gatewayConfig.getIsolation().getCustomId());
        Map<String, Object> params = assertInstanceOf(Map.class, gatewayConfig.getParams());
        assertEquals(DEPLOY_PATH + "/inst-a", params.get("root_path"));
    }

    @Test
    void acquire_reusesSharedContainerManagerAcrossInstances() throws Exception {
        ReflectionTestUtils.setField(hook, "workspaceRegistry", registry);
        AgentLifecycleContext context = new AgentLifecycleContext("test-app");
        ContainerManager shared = mock(ContainerManager.class);
        context.setAttribute("containerManager", shared);
        SandboxConfig config = new SandboxConfig();
        config.setAutoCreateOnStartup(true);

        invokeAcquire(context, gatewayConfig("edp-inst-a"), config, "inst-a");
        invokeAcquire(context, gatewayConfig("edp-inst-b"), config, "inst-b");

        assertSame(shared, context.getAttribute("containerManager"));
        verify(shared).acquire(eq("edp-inst-a"), any(SandboxGatewayConfig.class));
        verify(shared).acquire(eq("edp-inst-b"), any(SandboxGatewayConfig.class));
    }

    @Test
    void acquireFailure_localExecuteFallbackLogsRealInstanceName() throws Exception {
        ReflectionTestUtils.setField(hook, "fallbackPolicy", SandboxFallbackPolicy.LOCAL_EXECUTE);
        SandboxConfig config = new SandboxConfig();
        config.setServiceUrl("http://jiuwenbox:8080");
        Logger initHookLogger = assertInstanceOf(Logger.class, LoggerFactory.getLogger(SandboxInitHook.class));
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        initHookLogger.addAppender(appender);
        try {
            Method method = SandboxInitHook.class.getDeclaredMethod("handleAcquireFailure", RuntimeException.class,
                    SandboxConfig.class, String.class);
            method.setAccessible(true);
            method.invoke(hook, new SandboxOperationException("connection refused"), config, "inst-a");
        } finally {
            initHookLogger.detachAppender(appender);
            appender.stop();
        }
        boolean isLoggedWithRealInstance = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("[EDP-SANDBOX-FALLBACK]") && message.contains("instance=inst-a"));
        assertTrue(isLoggedWithRealInstance);
    }

    private void invokeAcquire(AgentLifecycleContext context, SandboxGatewayConfig gatewayConfig, SandboxConfig config,
            String instanceName) throws Exception {
        Method method = SandboxInitHook.class.getDeclaredMethod("acquireSandboxContainerIfNeeded",
                AgentLifecycleContext.class, SandboxGatewayConfig.class, SandboxConfig.class, String.class);
        method.setAccessible(true);
        method.invoke(hook, context, gatewayConfig, config, instanceName);
    }

    private SandboxGatewayConfig gatewayConfig(String customId) {
        return SandboxGatewayConfig.builder().gatewayUrl("http://127.0.0.1:1")
                .isolation(SandboxIsolationConfig.builder().customId(customId).build()).build();
    }
}
