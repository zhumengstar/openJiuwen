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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.edp.config.SessionStateStore;
import com.openjiuwen.edp.rail.ExecutionLimitRail;
import com.openjiuwen.service.spec.hosting.ScopedRuntimeRedisClient;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * 阶段二缺口: Redis 实际 key 检查（三路径运行期）.
 *
 * <p>验证运行期三路径 Redis key 隔离：
 * <ul>
 *     <li>路径一：EDPA {@link ExecutionLimitRail} — key 含实例段</li>
 *     <li>路径二：EDPA {@link SessionStateStore} — key 含实例段</li>
 *     <li>路径三：Runtime {@link ScopedRuntimeRedisClient} — namespace 前缀隔离</li>
 * </ul>
 *
 * <p>对应验收项：AC-9 会话隔离落地 / ST-9~ST-11 三路径隔离 / P2-3 Redis key 按实例区分。</p>
 */
@DisplayName("Redis key 检查 — 三路径运行期隔离")
class RuntimeRedisKeyTest {
    // ===== 路径三：ScopedRuntimeRedisClient namespace =====
    @Test
    @DisplayName("namespace 格式为 runtime:hosted:v1:{base64(app)}:{base64(agentId)}:")
    void namespace_formatCorrect() {
        String ns = ScopedRuntimeRedisClient.namespace("my-app", "alpha");
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String expectedApp = encoder.encodeToString("my-app".getBytes(StandardCharsets.UTF_8));
        String expectedAgent = encoder.encodeToString("alpha".getBytes(StandardCharsets.UTF_8));
        assertThat(ns).isEqualTo("runtime:hosted:v1:" + expectedApp + ":" + expectedAgent + ":");
    }

    @Test
    @DisplayName("不同 agentId 生成不同 namespace 前缀")
    void namespace_differentAgentIds_differentPrefixes() {
        String nsAlpha = ScopedRuntimeRedisClient.namespace("my-app", "alpha");
        String nsBeta = ScopedRuntimeRedisClient.namespace("my-app", "beta");
        assertThat(nsAlpha).isNotEqualTo(nsBeta);
        // namespace 使用 Base64 URL 安全编码，验证编码后的值
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String encodedAlpha = encoder.encodeToString("alpha".getBytes(StandardCharsets.UTF_8));
        String encodedBeta = encoder.encodeToString("beta".getBytes(StandardCharsets.UTF_8));
        assertThat(nsAlpha).contains(encodedAlpha);
        assertThat(nsBeta).contains(encodedBeta);
    }

    @Test
    @DisplayName("不同 applicationName 生成不同 namespace 前缀")
    void namespace_differentAppNames_differentPrefixes() {
        String nsApp1 = ScopedRuntimeRedisClient.namespace("app-one", "alpha");
        String nsApp2 = ScopedRuntimeRedisClient.namespace("app-two", "alpha");
        assertThat(nsApp1).isNotEqualTo(nsApp2);
    }

    @Test
    @DisplayName("同 conversationId 不同实例 → ScopedRuntimeRedisClient 物理不同 key")
    void scopedClient_sameLogicalKey_diffInstances_diffPhysicalKeys() {
        RuntimeRedisClient mockDelegate = mock(RuntimeRedisClient.class);
        when(mockDelegate.get(anyString())).thenReturn(null);

        String prefixA = ScopedRuntimeRedisClient.namespace("test-app", "alpha");
        String prefixB = ScopedRuntimeRedisClient.namespace("test-app", "beta");

        ScopedRuntimeRedisClient clientA = new ScopedRuntimeRedisClient(mockDelegate, prefixA);
        ScopedRuntimeRedisClient clientB = new ScopedRuntimeRedisClient(mockDelegate, prefixB);

        clientA.get("session:conv-123");
        clientB.get("session:conv-123");

        // 验证底层 delegate 收到不同物理 key
        verify(mockDelegate).get(prefixA + "session:conv-123");
        verify(mockDelegate).get(prefixB + "session:conv-123");
    }

    @Test
    @DisplayName("ScopedRuntimeRedisClient set 操作物理 key 包含前缀")
    void scopedClient_set_prependsPrefix() {
        RuntimeRedisClient mockDelegate = mock(RuntimeRedisClient.class);
        when(mockDelegate.set(anyString(), anyString())).thenReturn("OK");

        String prefix = ScopedRuntimeRedisClient.namespace("test-app", "alpha");
        ScopedRuntimeRedisClient client = new ScopedRuntimeRedisClient(mockDelegate, prefix);

        client.set("task:abc", "value");

        verify(mockDelegate).set(prefix + "task:abc", "value");
    }

    @Test
    @DisplayName("ScopedRuntimeRedisClient 拒绝嵌套 scope")
    void scopedClient_rejectsNestedScope() {
        RuntimeRedisClient mockDelegate = mock(RuntimeRedisClient.class);
        String prefix = ScopedRuntimeRedisClient.namespace("test-app", "alpha");
        ScopedRuntimeRedisClient inner = new ScopedRuntimeRedisClient(mockDelegate, prefix);

        assertThatThrownBy(() -> new ScopedRuntimeRedisClient(inner, "nested:"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Nested");
    }

    @Test
    @DisplayName("ScopedRuntimeRedisClient 拒绝空或含通配符的前缀")
    void scopedClient_rejectsInvalidPrefix() {
        RuntimeRedisClient mockDelegate = mock(RuntimeRedisClient.class);
        assertThatThrownBy(() -> new ScopedRuntimeRedisClient(mockDelegate, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScopedRuntimeRedisClient(mockDelegate, "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScopedRuntimeRedisClient(mockDelegate, "prefix*"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScopedRuntimeRedisClient(mockDelegate, "prefix?"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("ScopedRuntimeRedisClient close 不关闭底层 delegate")
    void scopedClient_close_doesNotCloseDelegate() {
        RuntimeRedisClient mockDelegate = mock(RuntimeRedisClient.class);
        String prefix = ScopedRuntimeRedisClient.namespace("test-app", "alpha");
        ScopedRuntimeRedisClient client = new ScopedRuntimeRedisClient(mockDelegate, prefix);

        client.close();
        // delegate 仍然可用
        client.get("any-key");
        verify(mockDelegate).get(prefix + "any-key");
    }

    // ===== 三路径综合隔离验证 =====

    @Test
    @DisplayName("三路径全隔离 — ExecutionLimitRail / SessionStateStore / ScopedRuntimeRedisClient key 互不相同")
    void threePathIsolation_allKeysDifferent()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        String instanceName = "gamma";
        String conversationId = "conv-xyz";

        // 路径一：ExecutionLimitRail
        ExecutionLimitRail rail = new ExecutionLimitRail(new ActRuleConfig(), instanceName);
        java.lang.reflect.Method railMethod = ExecutionLimitRail.class.getDeclaredMethod("redisKey", String.class);
        railMethod.setAccessible(true);
        Object railKeyResult = railMethod.invoke(rail, conversationId);
        String railKey = null;
        if (railKeyResult instanceof String) {
            railKey = (String) railKeyResult;
        }

        // 路径二：SessionStateStore
        SessionStateStore store = new SessionStateStore(instanceName);
        java.lang.reflect.Method storeMethod = SessionStateStore.class.getDeclaredMethod("redisKey", String.class);
        storeMethod.setAccessible(true);
        Object storeKeyResult = storeMethod.invoke(store, conversationId);
        String storeKey = null;
        if (storeKeyResult instanceof String) {
            storeKey = (String) storeKeyResult;
        }

        // 路径三：ScopedRuntimeRedisClient
        String scopedPrefix = ScopedRuntimeRedisClient.namespace("edpa-app", instanceName);
        String scopedKey = scopedPrefix + "a2a:task:" + conversationId;

        // 三路径 key 互不相同
        assertThat(railKey).isNotEqualTo(storeKey);
        assertThat(railKey).isNotEqualTo(scopedKey);
        assertThat(storeKey).isNotEqualTo(scopedKey);

        // 均包含实例标识（路径一/二使用原始名称，路径三使用 Base64 编码）
        assertThat(railKey).contains(instanceName);
        assertThat(storeKey).contains(instanceName);
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String encodedInstance = encoder.encodeToString(instanceName.getBytes(StandardCharsets.UTF_8));
        assertThat(scopedKey).contains(encodedInstance);

        // 格式验证
        assertThat(railKey).isEqualTo("edpa:toolcount:gamma:conv-xyz");
        assertThat(storeKey).isEqualTo("edpa:session:gamma:conv-xyz:state");
        assertThat(scopedKey).startsWith("runtime:hosted:v1:");
    }

    @Test
    @DisplayName("同 conversationId 两实例三路径 key 全部不同")
    void threePathIsolation_sameConvTwoInstances_allKeysDifferent()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        String convId = "shared-conv";
        String[] instances = {"alpha", "beta"};

        for (int i = 0; i < instances.length; i++) {
            String inst = instances[i];
            String other = instances[1 - i];

            // EDPA 两路径
            ExecutionLimitRail rail = new ExecutionLimitRail(new ActRuleConfig(), inst);
            java.lang.reflect.Method railMethod = ExecutionLimitRail.class.getDeclaredMethod("redisKey", String.class);
            railMethod.setAccessible(true);
            Object railKeyResult = railMethod.invoke(rail, convId);
            String railKey = null;
            if (railKeyResult instanceof String) {
                railKey = (String) railKeyResult;
            }

            SessionStateStore store = new SessionStateStore(inst);
            java.lang.reflect.Method storeMethod =
                    SessionStateStore.class.getDeclaredMethod("redisKey", String.class);
            storeMethod.setAccessible(true);
            Object storeKeyResult = storeMethod.invoke(store, convId);
            String storeKey = null;
            if (storeKeyResult instanceof String) {
                storeKey = (String) storeKeyResult;
            }

            // Runtime 路径
            String scopedKey = ScopedRuntimeRedisClient.namespace("edpa-app", inst) + "task:" + convId;

            // 与另一实例的对应 key 不同
            ExecutionLimitRail otherRail = new ExecutionLimitRail(new ActRuleConfig(), other);
            Object otherRailKeyResult = railMethod.invoke(otherRail, convId);
            String otherRailKey = null;
            if (otherRailKeyResult instanceof String) {
                otherRailKey = (String) otherRailKeyResult;
            }
            SessionStateStore otherStore = new SessionStateStore(other);
            java.lang.reflect.Method otherStoreMethod =
                    SessionStateStore.class.getDeclaredMethod("redisKey", String.class);
            otherStoreMethod.setAccessible(true);
            Object otherStoreKeyResult = otherStoreMethod.invoke(otherStore, convId);
            String otherStoreKey = null;
            if (otherStoreKeyResult instanceof String) {
                otherStoreKey = (String) otherStoreKeyResult;
            }
            String otherScopedKey = ScopedRuntimeRedisClient.namespace("edpa-app", other) + "task:" + convId;

            assertThat(railKey).isNotEqualTo(otherRailKey);
            assertThat(storeKey).isNotEqualTo(otherStoreKey);
            assertThat(scopedKey).isNotEqualTo(otherScopedKey);
        }
    }

    @Test
    @DisplayName("ScopedRuntimeRedisClient scanIter 返回逻辑 key（去除前缀）")
    void scopedClient_scanIter_returnsLogicalKeys() {
        RuntimeRedisClient mockDelegate = mock(RuntimeRedisClient.class);
        String prefix = ScopedRuntimeRedisClient.namespace("test-app", "alpha");
        when(mockDelegate.scanIter(anyString())).thenReturn(List.of(prefix + "task:1", prefix + "task:2"));

        ScopedRuntimeRedisClient client = new ScopedRuntimeRedisClient(mockDelegate, prefix);
        List<String> logicalKeys = client.scanIter("task:*");

        assertThat(logicalKeys).containsExactly("task:1", "task:2");
        // 逻辑 key 不包含前缀
        logicalKeys.forEach(k -> assertThat(k).doesNotStartWith("runtime:hosted:v1:"));
    }
}
