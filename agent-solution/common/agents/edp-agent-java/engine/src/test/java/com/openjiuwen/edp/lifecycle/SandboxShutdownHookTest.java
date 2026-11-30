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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.sysop.sandbox.ContainerManager;
import com.openjiuwen.service.spec.lifecycle.AgentLifecycleContext;

import org.junit.jupiter.api.Test;

import java.util.Set;

/**
 * 沙箱清理生命周期钩子单元测试。
 *
 * <p>验证关闭时从共享容器管理器逐一释放全部实例的容器句柄
 * （多实例形态下 ContainerManager 为进程内单例，keys() 聚合全部实例）。</p>
 */
class SandboxShutdownHookTest {
    @Test
    void onShutdown_releasesAllAcquiredKeys() {
        AgentLifecycleContext context = new AgentLifecycleContext("test-app");
        ContainerManager containerMgr = mock(ContainerManager.class);
        when(containerMgr.keys()).thenReturn(Set.of("edp-inst-a", "edp-inst-b"));
        context.setAttribute("containerManager", containerMgr);

        new SandboxShutdownHook().onShutdown(context);

        verify(containerMgr).release("edp-inst-a");
        verify(containerMgr).release("edp-inst-b");
    }

    @Test
    void onShutdown_withoutManagerCompletesQuietly() {
        assertDoesNotThrow(() -> new SandboxShutdownHook().onShutdown(new AgentLifecycleContext("test-app")));
    }
}
