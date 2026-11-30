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

package com.openjiuwen.edp.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.util.Optional;

/**
 * 沙箱工作区注册表单元测试。
 *
 * <p>验证实例部署器注册、归属 ThreadLocal、sandbox↔instance 映射登记/反查/清理、
 * 健康状态委托查询与单实例判定。</p>
 */
class SandboxWorkspaceRegistryTest {
    private final SandboxWorkspaceRegistry registry = new SandboxWorkspaceRegistry();

    @Test
    void register_thenDeployerLookupReturnsIt() {
        SandboxWorkspaceDeployer deployer = mock(SandboxWorkspaceDeployer.class);
        registry.register("inst-a", deployer);
        assertEquals(Optional.of(deployer), registry.deployer("inst-a"));
    }

    @Test
    void deployer_unknownInstanceReturnsEmpty() {
        assertEquals(Optional.empty(), registry.deployer("nobody"));
    }

    @Test
    void attribution_setCurrentAndClear() {
        registry.setAttribution("inst-a");
        assertEquals("inst-a", registry.currentAttribution());
        registry.clearAttribution();
        assertNull(registry.currentAttribution());
    }

    @Test
    void recordSandbox_thenResolveInstanceBySandboxId() {
        registry.recordSandbox("sbx-1", "inst-a");
        assertEquals(Optional.of("inst-a"), registry.resolveInstanceBySandboxId("sbx-1"));
        assertEquals(Optional.empty(), registry.resolveInstanceBySandboxId("sbx-unknown"));
    }

    @Test
    void evictSandbox_removesMapping() {
        registry.recordSandbox("sbx-1", "inst-a");
        registry.evictSandbox("sbx-1");
        assertEquals(Optional.empty(), registry.resolveInstanceBySandboxId("sbx-1"));
    }

    @Test
    void isUnhealthy_unknownInstanceIsHealthy() {
        assertFalse(registry.isUnhealthy("nobody"));
    }

    @Test
    void isUnhealthy_delegatesToDeployerHealth() {
        SandboxWorkspaceDeployer deployer = mock(SandboxWorkspaceDeployer.class);
        registry.register("inst-a", deployer);
        when(deployer.isHealthy()).thenReturn(true);
        assertFalse(registry.isUnhealthy("inst-a"));
        when(deployer.isHealthy()).thenReturn(false);
        assertTrue(registry.isUnhealthy("inst-a"));
    }

    @Test
    void soleInstance_emptyWhenNoneRegistered() {
        assertEquals(Optional.empty(), registry.soleInstance());
    }

    @Test
    void soleInstance_presentWhenSingleRegistered() {
        registry.register("inst-a", mock(SandboxWorkspaceDeployer.class));
        assertEquals(Optional.of("inst-a"), registry.soleInstance());
    }

    @Test
    void soleInstance_emptyWhenMultipleRegistered() {
        registry.register("inst-a", mock(SandboxWorkspaceDeployer.class));
        registry.register("inst-b", mock(SandboxWorkspaceDeployer.class));
        assertEquals(Optional.empty(), registry.soleInstance());
    }
}
