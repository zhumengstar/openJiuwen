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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.sandbox.SandboxWorkspaceDeployer;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * EDPA 沙箱生命周期回调单元测试。
 *
 * <p>验证事件分派（after_create/after_recreate 定向重部署、after_delete 映射清理）、
 * 归属判定优先级（ThreadLocal → stale_sandbox_id 反查 → 单实例默认）、
 * 双触发去重与全量自捕获。</p>
 */
class EdpSandboxLifecycleHookTest {
    private final SandboxWorkspaceRegistry registry = mock(SandboxWorkspaceRegistry.class);

    private final SandboxWorkspaceDeployer deployer = mock(SandboxWorkspaceDeployer.class);

    private EdpSandboxLifecycleHook hook;

    @BeforeEach
    void setUp() {
        hook = new EdpSandboxLifecycleHook(registry);
    }

    private Map<String, Object> ctx(String key, Object value) {
        Map<String, Object> context = new HashMap<>();
        context.put(key, value);
        return context;
    }

    private Map<String, Object> ctx(String key1, Object value1, String key2, Object value2) {
        Map<String, Object> context = new HashMap<>();
        context.put(key1, value1);
        context.put(key2, value2);
        return context;
    }

    @Test
    void afterCreate_usesThreadLocalAttribution() {
        when(registry.currentAttribution()).thenReturn("inst-a");
        when(registry.deployer("inst-a")).thenReturn(Optional.of(deployer));
        when(deployer.deployTo("sbx-new", "after_create")).thenReturn(true);
        hook.onEvent("after_create", ctx("sandbox_id", "sbx-new", "reason", "initial"));
        verify(deployer).deployTo("sbx-new", "after_create");
        verify(registry).recordSandbox("sbx-new", "inst-a");
    }

    @Test
    void afterRecreate_usesThreadLocalAttribution() {
        when(registry.currentAttribution()).thenReturn("inst-a");
        when(registry.deployer("inst-a")).thenReturn(Optional.of(deployer));
        when(deployer.deployTo("sbx-new", "after_recreate")).thenReturn(true);
        hook.onEvent("after_recreate", ctx("sandbox_id", "sbx-new", "stale_sandbox_id", "sbx-old"));
        verify(deployer).deployTo("sbx-new", "after_recreate");
        verify(registry).recordSandbox("sbx-new", "inst-a");
    }

    @Test
    void afterRecreate_resolvesByStaleSandboxIdWhenNoAttribution() {
        when(registry.currentAttribution()).thenReturn(null);
        when(registry.resolveInstanceBySandboxId("sbx-old")).thenReturn(Optional.of("inst-b"));
        when(registry.deployer("inst-b")).thenReturn(Optional.of(deployer));
        when(deployer.deployTo("sbx-new", "after_recreate")).thenReturn(true);
        hook.onEvent("after_recreate", ctx("sandbox_id", "sbx-new", "stale_sandbox_id", "sbx-old"));
        verify(deployer).deployTo("sbx-new", "after_recreate");
        verify(registry).recordSandbox("sbx-new", "inst-b");
    }

    @Test
    void afterRecreate_fallsBackToSoleInstance() {
        when(registry.currentAttribution()).thenReturn(null);
        when(registry.resolveInstanceBySandboxId("sbx-old")).thenReturn(Optional.empty());
        when(registry.soleInstance()).thenReturn(Optional.of("default"));
        when(registry.deployer("default")).thenReturn(Optional.of(deployer));
        when(deployer.deployTo("sbx-new", "after_recreate")).thenReturn(true);
        hook.onEvent("after_recreate", ctx("sandbox_id", "sbx-new", "stale_sandbox_id", "sbx-old"));
        verify(deployer).deployTo("sbx-new", "after_recreate");
    }

    @Test
    void afterRecreate_skipsWhenMultiInstanceAndNoAttribution() {
        when(registry.currentAttribution()).thenReturn(null);
        when(registry.resolveInstanceBySandboxId("sbx-old")).thenReturn(Optional.empty());
        when(registry.soleInstance()).thenReturn(Optional.empty());
        hook.onEvent("after_recreate", ctx("sandbox_id", "sbx-new", "stale_sandbox_id", "sbx-old"));
        verify(registry, never()).recordSandbox(anyString(), anyString());
    }

    @Test
    void afterRecreate_duplicateEventDeploysOnlyOnce() {
        when(registry.currentAttribution()).thenReturn("inst-a");
        when(registry.deployer("inst-a")).thenReturn(Optional.of(deployer));
        when(deployer.deployTo("sbx-new", "after_recreate")).thenReturn(true);
        Map<String, Object> context = ctx("sandbox_id", "sbx-new", "stale_sandbox_id", "sbx-old");
        hook.onEvent("after_recreate", context);
        hook.onEvent("after_recreate", context);
        verify(deployer).deployTo("sbx-new", "after_recreate");
    }

    @Test
    void afterCreate_withoutSandboxIdSkips() {
        when(registry.currentAttribution()).thenReturn("inst-a");
        hook.onEvent("after_create", ctx("reason", "initial"));
        verify(deployer, never()).deployTo(anyString(), anyString());
    }

    @Test
    void afterCreate_unregisteredInstanceSkipsQuietly() {
        when(registry.currentAttribution()).thenReturn("ghost");
        when(registry.deployer("ghost")).thenReturn(Optional.empty());
        assertDoesNotThrow(() -> hook.onEvent("after_create", ctx("sandbox_id", "sbx-new")));
        verify(deployer, never()).deployTo(anyString(), anyString());
    }

    @Test
    void deployFailure_doesNotRecordSandbox() {
        when(registry.currentAttribution()).thenReturn("inst-a");
        when(registry.deployer("inst-a")).thenReturn(Optional.of(deployer));
        when(deployer.deployTo("sbx-new", "after_create")).thenReturn(false);
        hook.onEvent("after_create", ctx("sandbox_id", "sbx-new"));
        verify(registry, never()).recordSandbox(anyString(), anyString());
    }

    @Test
    void afterDelete_evictsSandboxMapping() {
        hook.onEvent("after_delete", ctx("sandbox_id", "sbx-old", "new_sandbox_id", "sbx-new"));
        verify(registry).evictSandbox("sbx-old");
    }

    @Test
    void afterDelete_evictsAllDeletedIds() {
        hook.onEvent("after_delete", ctx("deleted_sandbox_ids", List.of("sbx-1", "sbx-2")));
        verify(registry).evictSandbox("sbx-1");
        verify(registry).evictSandbox("sbx-2");
    }

    @Test
    void afterDelete_secondBatchWithDifferentIdsStillEvicts() {
        hook.onEvent("after_delete", ctx("deleted_sandbox_ids", List.of("sbx-1", "sbx-2")));
        hook.onEvent("after_delete", ctx("deleted_sandbox_ids", List.of("sbx-3", "sbx-4")));
        verify(registry).evictSandbox("sbx-1");
        verify(registry).evictSandbox("sbx-2");
        verify(registry).evictSandbox("sbx-3");
        verify(registry).evictSandbox("sbx-4");
    }

    @Test
    void afterDelete_forgetsDeployedRecordAndSeenEvents() {
        SandboxWorkspaceRegistry realRegistry = new SandboxWorkspaceRegistry();
        realRegistry.register("inst-a", deployer);
        EdpSandboxLifecycleHook realHook = new EdpSandboxLifecycleHook(realRegistry);
        when(deployer.deployTo("sbx-1", "after_create")).thenReturn(true);

        realHook.onEvent("after_create", ctx("sandbox_id", "sbx-1"));
        verify(deployer).deployTo("sbx-1", "after_create");
        assertTrue(realRegistry.resolveInstanceBySandboxId("sbx-1").isPresent());

        realHook.onEvent("after_delete", ctx("sandbox_id", "sbx-1"));
        verify(deployer).forget("sbx-1");
        assertTrue(realRegistry.resolveInstanceBySandboxId("sbx-1").isEmpty());

        realHook.onEvent("after_create", ctx("sandbox_id", "sbx-1"));
        verify(deployer, times(2)).deployTo("sbx-1", "after_create");
    }

    @Test
    void beforeEvents_onlyObserve() {
        when(registry.currentAttribution()).thenReturn("inst-a");
        hook.onEvent("before_create", ctx("reason", "initial"));
        hook.onEvent("before_recreate", ctx("stale_sandbox_id", "sbx-old"));
        hook.onEvent("before_delete", ctx("reason", "teardown"));
        verify(deployer, never()).deployTo(anyString(), anyString());
        verify(registry, never()).evictSandbox(anyString());
    }

    @Test
    void onEvent_capturesAllFailures() {
        when(registry.currentAttribution()).thenReturn("inst-a");
        when(registry.deployer("inst-a")).thenReturn(Optional.of(deployer));
        when(deployer.deployTo(anyString(), anyString())).thenThrow(new IllegalStateException("boom"));
        assertDoesNotThrow(() -> hook.onEvent("after_create", ctx("sandbox_id", "sbx-new")));
        assertDoesNotThrow(() -> hook.onEvent("after_delete", ctx("sandbox_id", "sbx-old")));
    }
}
