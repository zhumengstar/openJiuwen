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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.edp.assembly.EdpaAssemblyResult;
import com.openjiuwen.edp.assembly.InstanceAssemblyResult;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler.InitResult;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * EdpaInstanceManagementController 运维可观测接口测试（设计文档 §7.4 InstanceSessionIsolationTest 运维接口验证）.
 *
 * <p>验证三个运维 REST 端点的行为：
 * <ul>
 *   <li>{@code GET /edpa/manage/instances} — 实例清单返回</li>
 *   <li>{@code GET /edpa/manage/instances/{name}/sessions} — 按实例检索会话列表</li>
 *   <li>{@code GET /edpa/manage/instances/{name}/sessions/{convId}} — 会话存储状态详情</li>
 * </ul>
 * 以及 Redis 不可用时的降级行为和 scoped key 前缀构造正确性。</p>
 */
@DisplayName("EdpaInstanceManagementController 运维可观测接口测试")
class EdpaInstanceManagementControllerTest {
    private static final String APP_NAME = "test-app";
    private static final String INSTANCE_A = "code-assistant";
    private static final String INSTANCE_B = "data-assistant";

    private EdpaAssemblyResult assemblyResult;
    @SuppressWarnings("unchecked")
    private ObjectProvider<RuntimeRedisClient> redisClientProvider;
    private RuntimeRedisClient redisClient;
    private Environment environment;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        assemblyResult = mock(EdpaAssemblyResult.class);
        redisClientProvider = mock(ObjectProvider.class);
        redisClient = mock(RuntimeRedisClient.class);
        environment = mock(Environment.class);

        when(environment.getProperty("spring.application.name", "default")).thenReturn(APP_NAME);
    }

    /**
     * 构造 scoped 物理 key 前缀（与控制器 scopedPrefix 方法逻辑一致）.
     *
     * @param agentId 代理 ID
     * @return Base64 编码后的 scoped key 前缀字符串
     */
    private String expectedScopedPrefix(String agentId) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return "runtime:hosted:v1:"
                + encoder.encodeToString(APP_NAME.getBytes(StandardCharsets.UTF_8))
                + ":" + encoder.encodeToString(agentId.getBytes(StandardCharsets.UTF_8)) + ":";
    }

    /**
     * 构造完整的物理 checkpoint key.
     *
     * @param instanceName   实例名称
     * @param conversationId 会话 ID
     * @return 完整的物理 checkpoint key 字符串
     */
    private String buildPhysicalCheckpointKey(String instanceName, String conversationId) {
        return expectedScopedPrefix(instanceName)
                + instanceName + ":" + conversationId + ":agent:" + instanceName + ":agent_state_blobs";
    }

    private InstanceAssemblyResult mockInstance(String name, String workspacePath, boolean initialized) {
        InstanceAssemblyResult result = mock(InstanceAssemblyResult.class);
        when(result.getInstanceName()).thenReturn(name);

        InstanceConfigMerger.MergedConfig merged = mock(InstanceConfigMerger.MergedConfig.class);
        when(merged.getWorkspacePath()).thenReturn(workspacePath);
        when(result.getMergedConfig()).thenReturn(merged);

        InitResult initResult = mock(InitResult.class);
        DeepAgent deepAgent = mock(DeepAgent.class);
        when(deepAgent.isInitialized()).thenReturn(initialized);
        when(initResult.getDeepAgent()).thenReturn(deepAgent);
        when(result.getInitResult()).thenReturn(initResult);

        return result;
    }

    private EdpaInstanceManagementController createController() {
        return new EdpaInstanceManagementController(assemblyResult, redisClientProvider, environment);
    }

    @Test
    @DisplayName("listInstances — 多实例模式返回实例清单")
    void listInstances_multiInstance_returnsList() {
        InstanceAssemblyResult instA = mockInstance(INSTANCE_A, "/data/workspaces/code-assistant", true);
        InstanceAssemblyResult instB = mockInstance(INSTANCE_B, "/data/workspaces/data-assistant", true);
        when(assemblyResult.isMultiInstance()).thenReturn(true);
        when(assemblyResult.getInstances()).thenReturn(List.of(instA, instB));

        EdpaInstanceManagementController controller = createController();
        List<Map<String, Object>> result = controller.listInstances();

        assertEquals(2, result.size());

        Map<String, Object> infoA = result.get(0);
        assertEquals(INSTANCE_A, infoA.get("instanceName"));
        assertEquals("/data/workspaces/code-assistant", infoA.get("workspace"));
        assertEquals(true, infoA.get("initialized"));

        Map<String, Object> infoB = result.get(1);
        assertEquals(INSTANCE_B, infoB.get("instanceName"));
        assertEquals("/data/workspaces/data-assistant", infoB.get("workspace"));
    }

    @Test
    @DisplayName("listInstances — 单实例模式返回空列表")
    void listInstances_singleInstance_returnsEmpty() {
        when(assemblyResult.isMultiInstance()).thenReturn(false);

        EdpaInstanceManagementController controller = createController();
        List<Map<String, Object>> result = controller.listInstances();

        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("listInstances — 实例未初始化时 initialized=false")
    void listInstances_uninitializedInstance_returnsFalse() {
        InstanceAssemblyResult inst = mockInstance(INSTANCE_A, "/data/workspaces/code-assistant", false);
        when(assemblyResult.isMultiInstance()).thenReturn(true);
        when(assemblyResult.getInstances()).thenReturn(List.of(inst));

        EdpaInstanceManagementController controller = createController();
        List<Map<String, Object>> result = controller.listInstances();

        assertEquals(1, result.size());
        assertEquals(false, result.get(0).get("initialized"));
    }

    @Test
    @DisplayName("listSessions — 返回指定实例的会话 ID 列表")
    void listSessions_returnsSessionIds() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        String prefix = expectedScopedPrefix(INSTANCE_A);
        String key1 = buildPhysicalCheckpointKey(INSTANCE_A, "conv-001");
        String key2 = buildPhysicalCheckpointKey(INSTANCE_A, "conv-002");
        when(redisClient.scanIter(prefix + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs"))
                .thenReturn(List.of(key1, key2));

        EdpaInstanceManagementController controller = createController();
        List<String> sessions = controller.listSessions(INSTANCE_A);

        assertEquals(2, sessions.size());
        assertTrue(sessions.contains("conv-001"));
        assertTrue(sessions.contains("conv-002"));
    }

    @Test
    @DisplayName("listSessions — 不含其他实例的会话（隔离验证）")
    void listSessions_excludesOtherInstanceSessions() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        String prefix = expectedScopedPrefix(INSTANCE_A);
        // 实例 A 的会话
        String keyA = buildPhysicalCheckpointKey(INSTANCE_A, "conv-a-001");
        when(redisClient.scanIter(prefix + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs"))
                .thenReturn(List.of(keyA));

        EdpaInstanceManagementController controller = createController();
        List<String> sessionsA = controller.listSessions(INSTANCE_A);

        // 实例 B 的会话查询返回不同结果
        String prefixB = expectedScopedPrefix(INSTANCE_B);
        String keyB = buildPhysicalCheckpointKey(INSTANCE_B, "conv-b-001");
        when(redisClient.scanIter(prefixB + INSTANCE_B + ":*:agent:" + INSTANCE_B + ":agent_state_blobs"))
                .thenReturn(List.of(keyB));
        List<String> sessionsB = controller.listSessions(INSTANCE_B);

        assertEquals(1, sessionsA.size());
        assertEquals("conv-a-001", sessionsA.get(0));
        assertFalse(sessionsA.contains("conv-b-001"));

        assertEquals(1, sessionsB.size());
        assertEquals("conv-b-001", sessionsB.get(0));
        assertFalse(sessionsB.contains("conv-a-001"));
    }

    @Test
    @DisplayName("listSessions — 无会话时返回空列表")
    void listSessions_noSessions_returnsEmpty() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);
        when(redisClient.scanIter(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(List.of());

        EdpaInstanceManagementController controller = createController();
        List<String> sessions = controller.listSessions(INSTANCE_A);

        assertTrue(sessions.isEmpty());
    }

    @Test
    @DisplayName("listSessions — Redis 不可用时返回空列表（降级）")
    void listSessions_redisUnavailable_returnsEmpty() {
        when(redisClientProvider.getIfAvailable()).thenReturn(null);

        EdpaInstanceManagementController controller = createController();
        List<String> sessions = controller.listSessions(INSTANCE_A);

        assertTrue(sessions.isEmpty());
    }

    @Test
    @DisplayName("listSessions — 物理 key 缺少 scoped 前缀时仍可解析逻辑 key")
    void listSessions_keyWithoutPrefix_stillParsable() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        // 模拟 scanIter 返回不含 scoped 前缀的 key（异常但需健壮处理）
        String bareKey = INSTANCE_A + ":conv-999:agent:" + INSTANCE_A + ":agent_state_blobs";
        String prefix = expectedScopedPrefix(INSTANCE_A);
        when(redisClient.scanIter(prefix + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs"))
                .thenReturn(List.of(bareKey));

        EdpaInstanceManagementController controller = createController();
        List<String> sessions = controller.listSessions(INSTANCE_A);

        assertEquals(1, sessions.size());
        assertEquals("conv-999", sessions.get(0));
    }

    @Test
    @DisplayName("getSessionDetail — 返回会话存储 key 与存在状态")
    void getSessionDetail_returnsKeyAndStatus() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        String prefix = expectedScopedPrefix(INSTANCE_A);
        String checkpointPhysicalKey = prefix + INSTANCE_A + ":conv-001:agent:" + INSTANCE_A + ":agent_state_blobs";
        String toolCountKey = "edpa:toolcount:" + INSTANCE_A + ":conv-001";

        when(redisClient.exists(checkpointPhysicalKey)).thenReturn(true);
        when(redisClient.exists(toolCountKey)).thenReturn(false);

        EdpaInstanceManagementController controller = createController();
        Map<String, Object> detail = controller.getSessionDetail(INSTANCE_A, "conv-001");

        assertNotNull(detail);
        assertEquals(INSTANCE_A + ":conv-001:agent:" + INSTANCE_A + ":agent_state_blobs",
                detail.get("checkpointKey"));
        assertEquals(true, detail.get("checkpointExists"));
        assertEquals(toolCountKey, detail.get("toolCountKey"));
        assertEquals(false, detail.get("toolCountExists"));
    }

    @Test
    @DisplayName("getSessionDetail — checkpoint 和 toolCount 均存在")
    void getSessionDetail_bothKeysExist() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        when(redisClient.exists(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);

        EdpaInstanceManagementController controller = createController();
        Map<String, Object> detail = controller.getSessionDetail(INSTANCE_A, "conv-002");

        assertEquals(true, detail.get("checkpointExists"));
        assertEquals(true, detail.get("toolCountExists"));
    }

    @Test
    @DisplayName("getSessionDetail — Redis 不可用时返回错误信息（降级）")
    void getSessionDetail_redisUnavailable_returnsError() {
        when(redisClientProvider.getIfAvailable()).thenReturn(null);

        EdpaInstanceManagementController controller = createController();
        Map<String, Object> detail = controller.getSessionDetail(INSTANCE_A, "conv-001");

        assertNotNull(detail);
        assertEquals("RuntimeRedisClient not available", detail.get("error"));
    }

    @Test
    @DisplayName("getSessionDetail — 不同实例的 key 不交叉（隔离验证）")
    void getSessionDetail_differentInstances_isolated() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        String prefixA = expectedScopedPrefix(INSTANCE_A);
        String prefixB = expectedScopedPrefix(INSTANCE_B);
        String checkpointKeyA = prefixA + INSTANCE_A + ":shared-conv:agent:" + INSTANCE_A + ":agent_state_blobs";
        String checkpointKeyB = prefixB + INSTANCE_B + ":shared-conv:agent:" + INSTANCE_B + ":agent_state_blobs";

        // 同一 conversationId 在不同实例有不同的物理 key
        when(redisClient.exists(checkpointKeyA)).thenReturn(true);
        when(redisClient.exists(checkpointKeyB)).thenReturn(false);

        EdpaInstanceManagementController controller = createController();
        Map<String, Object> detailA = controller.getSessionDetail(INSTANCE_A, "shared-conv");
        Map<String, Object> detailB = controller.getSessionDetail(INSTANCE_B, "shared-conv");

        assertEquals(true, detailA.get("checkpointExists"));
        assertEquals(false, detailB.get("checkpointExists"));
        // 逻辑 key 中实例名不同
        Object keyA = detailA.get("checkpointKey");
        assertTrue(keyA instanceof String);
        assertTrue(((String) keyA).contains(INSTANCE_A));
        Object keyB = detailB.get("checkpointKey");
        assertTrue(keyB instanceof String);
        assertTrue(((String) keyB).contains(INSTANCE_B));
    }

    // ========== scopedPrefix 构造正确性 ==========

    @Test
    @DisplayName("scopedPrefix — 物理 key 前缀格式与 ScopedRuntimeRedisClient.namespace() 一致")
    void scopedPrefix_matchesRuntimeFormat() {
        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        // 通过 listSessions 间接验证 scopedPrefix 构造
        // 控制器内部构造 pattern = prefix + instanceName + ":*:agent:" + instanceName + ":agent_state_blobs"
        // 我们用 ArgumentCaptor 捕获传给 scanIter 的 pattern，验证前缀格式
        String expectedPrefix = expectedScopedPrefix(INSTANCE_A);
        String expectedPattern = expectedPrefix + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs";

        when(redisClient.scanIter(expectedPattern)).thenReturn(List.of());

        EdpaInstanceManagementController controller = createController();
        controller.listSessions(INSTANCE_A);

        // 如果 pattern 不匹配，scanIter 会被用其他参数调用，返回默认空列表
        // 这里通过 verify 确认正确的 pattern 被使用
        org.mockito.Mockito.verify(redisClient).scanIter(expectedPattern);
    }

    @Test
    @DisplayName("scopedPrefix — 不同 applicationName 产生不同前缀")
    void scopedPrefix_differentApp_differentPrefix() {
        // 用不同的 applicationName 创建第二个 controller
        Environment env2 = mock(Environment.class);
        when(env2.getProperty("spring.application.name", "default")).thenReturn("other-app");

        when(redisClientProvider.getIfAvailable()).thenReturn(redisClient);

        // controller1: test-app
        EdpaInstanceManagementController controller1 = createController();
        String prefix1 = expectedScopedPrefix(INSTANCE_A);
        when(redisClient.scanIter(prefix1 + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs"))
                .thenReturn(List.of());

        // controller2: other-app
        EdpaInstanceManagementController controller2 = new EdpaInstanceManagementController(
                assemblyResult, redisClientProvider, env2);
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String prefix2 = "runtime:hosted:v1:"
                + encoder.encodeToString("other-app".getBytes(StandardCharsets.UTF_8))
                + ":" + encoder.encodeToString(INSTANCE_A.getBytes(StandardCharsets.UTF_8)) + ":";
        when(redisClient.scanIter(prefix2 + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs"))
                .thenReturn(List.of());

        controller1.listSessions(INSTANCE_A);
        controller2.listSessions(INSTANCE_A);

        // 验证两个不同的 pattern 都被调用
        org.mockito.Mockito.verify(redisClient).scanIter(
                prefix1 + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs");
        org.mockito.Mockito.verify(redisClient).scanIter(
                prefix2 + INSTANCE_A + ":*:agent:" + INSTANCE_A + ":agent_state_blobs");
    }
}
