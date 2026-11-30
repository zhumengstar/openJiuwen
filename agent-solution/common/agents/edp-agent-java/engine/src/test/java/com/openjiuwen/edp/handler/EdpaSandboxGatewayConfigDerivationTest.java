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

package com.openjiuwen.edp.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.lifecycle.EdpSandboxLifecycleHook;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Map;

/**
 * 多实例网关配置派生单元测试。
 *
 * <p>验证具名实例的隔离键/部署路径派生、extraParams 生命周期回调注入与
 * params 不携带错位 fallback 键（EdpaExtHandler 侧构建点）。</p>
 */
class EdpaSandboxGatewayConfigDerivationTest {
    private static final String HOOK_METHOD = "buildSandboxGatewayConfig";

    private final SandboxWorkspaceRegistry registry = new SandboxWorkspaceRegistry();

    private final EdpSandboxLifecycleHook lifecycleHook = new EdpSandboxLifecycleHook(registry);

    private SandboxConfig newConfig() {
        SandboxConfig config = new SandboxConfig();
        config.setServiceUrl("http://jiuwenbox:8080");
        config.setSkillDeployPath("/app/skills");
        config.setSandboxIdPrefix("edp");
        return config;
    }

    private SandboxGatewayConfig invoke(SandboxConfig config, String instanceName) throws Exception {
        Method method = EdpaExtHandler.class.getDeclaredMethod(HOOK_METHOD, SandboxConfig.class, String.class,
                EdpSandboxLifecycleHook.class);
        method.setAccessible(true);
        Object result = method.invoke(null, config, instanceName, lifecycleHook);
        return assertInstanceOf(SandboxGatewayConfig.class, result);
    }

    private Map<String, Object> extraParams(SandboxGatewayConfig config) {
        return assertInstanceOf(Map.class, config.getLauncherConfig().getExtraParams());
    }

    @Test
    void namedInstance_derivesCustomIdAndDeployPath() throws Exception {
        SandboxGatewayConfig config = invoke(newConfig(), "inst-a");
        assertEquals("edp-inst-a", config.getIsolation().getCustomId());
        Map<String, Object> params = assertInstanceOf(Map.class, config.getParams());
        assertEquals("/app/skills/inst-a", params.get("root_path"));
        Map<String, Object> policy = assertInstanceOf(Map.class, extraParams(config).get("policy"));
        Map<String, Object> filesystemPolicy = assertInstanceOf(Map.class, policy.get("filesystem_policy"));
        assertTrue(filesystemPolicy.get("read_write").toString().contains("/app/skills/inst-a"));
    }

    @Test
    void defaultInstance_keepsPrefixAndPath() throws Exception {
        SandboxGatewayConfig config = invoke(newConfig(), null);
        assertEquals("edp", config.getIsolation().getCustomId());
        Map<String, Object> params = assertInstanceOf(Map.class, config.getParams());
        assertEquals("/app/skills", params.get("root_path"));
    }

    @Test
    void extraParams_containLifecycleHookAndFallbackDisabled() throws Exception {
        Map<String, Object> extra = extraParams(invoke(newConfig(), "inst-a"));
        assertSame(lifecycleHook, extra.get("lifecycle_hook"));
        assertEquals(Boolean.FALSE, extra.get("fallback_on_failure"));
    }

    @Test
    void params_doNotCarryMisplacedFallbackKey() throws Exception {
        Map<String, Object> params = assertInstanceOf(Map.class, invoke(newConfig(), "inst-a").getParams());
        assertFalse(params.containsKey("fallback_on_failure"));
    }
}
