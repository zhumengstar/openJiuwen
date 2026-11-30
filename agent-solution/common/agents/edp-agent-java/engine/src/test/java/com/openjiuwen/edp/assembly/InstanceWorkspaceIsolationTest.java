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

import static com.openjiuwen.edp.EdpTestFixture.dualInstances;
import static com.openjiuwen.edp.EdpTestFixture.dualInstancesWithWorkspace;
import static com.openjiuwen.edp.EdpTestFixture.globalConfig;
import static com.openjiuwen.edp.EdpTestFixture.globalDeepProps;
import static com.openjiuwen.edp.EdpTestFixture.instanceConfig;
import static com.openjiuwen.edp.EdpTestFixture.instanceConfigWithWorkspace;
import static com.openjiuwen.edp.EdpTestFixture.mockInitResult;
import static com.openjiuwen.edp.EdpTestFixture.singleInstance;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;

import com.openjiuwen.edp.config.InstanceConfig;
import com.openjiuwen.edp.config.InstanceConfigMerger;
import com.openjiuwen.edp.handler.EdpaExtHandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.util.List;

/**
 * T-10: 工作空间路径推导与 DeepAgentConfig.workspacePath 绑定测试.
 *
 * <p>验证设计文档 §5.3 工作空间隔离：
 * <ul>
 *     <li>merge() 后 workspacePath 正确推导（未声明 → workspaces/&lt;instanceName&gt;）</li>
 *     <li>merge() 后声明值优先（instanceConfig.workspace 覆盖推导值）</li>
 *     <li>装配时 MergedConfig.workspacePath 正确传递给 performInit（绑定链路验证）</li>
 *     <li>装配后 InstanceAssemblyResult.getMergedConfig().getWorkspacePath() 与 merge() 值一致</li>
 *     <li>两实例 workspacePath 不同（装配期隔离）</li>
 * </ul>
 *
 * <p>使用 MockedStatic mock {@link EdpaExtHandler#performInit} 静态方法，
 * 隔离 performInit 内部的 Governance 加载、HarnessFactory 创建等重依赖。
 * 通过 ArgumentCaptor 捕获传入 performInit 的 MergedConfig 参数，
 * 验证 workspacePath 在装配链路中的正确传递。</p>
 *
 * <p>Mock 数据由 {@link com.openjiuwen.edp.EdpTestFixture} 统一提供。</p>
 */
@DisplayName("T-10: 工作空间路径推导与 workspacePath 绑定")
class InstanceWorkspaceIsolationTest {
    // ===== merge() 层：workspacePath 推导 =====
    @Test
    @DisplayName("merge() 未声明 workspace 时从实例名推导: workspaces/<instanceName>")
    void merge_workspaceDerivedFromInstanceName_whenNotDeclared() {
        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(globalConfig(), globalDeepProps(),
                        "data-assistant", instanceConfig());

        assertEquals("workspaces/data-assistant", merged.getWorkspacePath());
    }

    @Test
    @DisplayName("merge() 声明 workspace 时声明值优先")
    void merge_workspaceDeclaredValueTakesPrecedence() {
        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(globalConfig(), globalDeepProps(),
                        "data-assistant", instanceConfigWithWorkspace("workspaces/custom-ws"));

        assertEquals("workspaces/custom-ws", merged.getWorkspacePath());
    }

    @Test
    @DisplayName("merge() null instanceConfig 时从实例名推导 workspacePath")
    void merge_nullInstanceConfig_workspaceDerivedFromInstanceName() {
        InstanceConfigMerger.MergedConfig merged =
                InstanceConfigMerger.merge(globalConfig(), globalDeepProps(),
                        "code-assistant", null);

        assertEquals("workspaces/code-assistant", merged.getWorkspacePath());
    }

    // ===== 装配层：workspacePath 传递链路 =====

    @Test
    @DisplayName("装配时 MergedConfig.workspacePath（推导值）正确传递给 performInit")
    void assemble_derivedWorkspacePathPassedToPerformInit() {
        EdpaExtHandler.InitResult initResult = mockInitResult();
        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "test-agent".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            EdpaMultiInstanceAssembler.assemble(globalConfig(), globalDeepProps(),
                    singleInstance("test-agent", instanceConfig()), null);

            ArgumentCaptor<InstanceConfigMerger.MergedConfig> captor =
                    ArgumentCaptor.forClass(InstanceConfigMerger.MergedConfig.class);
            mocked.verify(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "test-agent".equals(params.getAgentName())), captor.capture()));

            assertEquals("workspaces/test-agent", captor.getValue().getWorkspacePath());
        }
    }

    @Test
    @DisplayName("装配时 MergedConfig.workspacePath（声明值）正确传递给 performInit")
    void assemble_declaredWorkspacePathPassedToPerformInit() {
        EdpaExtHandler.InitResult initResult = mockInitResult();
        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "test-agent".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            EdpaMultiInstanceAssembler.assemble(globalConfig(), globalDeepProps(),
                    singleInstance("test-agent", instanceConfigWithWorkspace("workspaces/custom-ws")), null);

            ArgumentCaptor<InstanceConfigMerger.MergedConfig> captor =
                    ArgumentCaptor.forClass(InstanceConfigMerger.MergedConfig.class);
            mocked.verify(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "test-agent".equals(params.getAgentName())), captor.capture()));

            assertEquals("workspaces/custom-ws", captor.getValue().getWorkspacePath());
        }
    }

    // ===== 装配结果：workspacePath 一致性 =====

    @Test
    @DisplayName("装配后 InstanceAssemblyResult.getMergedConfig().getWorkspacePath() 与 merge() 值一致")
    void assemble_resultWorkspacePathMatchesMergeResult() {
        InstanceConfig cfg = instanceConfigWithWorkspace("workspaces/isolation-check");

        // 独立调用 merge() 获取预期值
        InstanceConfigMerger.MergedConfig expectedMerged =
                InstanceConfigMerger.merge(globalConfig(), globalDeepProps(), "iso-agent", cfg);

        EdpaExtHandler.InitResult initResult = mockInitResult();
        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "iso-agent".equals(params.getAgentName())), any()))
                    .thenReturn(initResult);

            List<InstanceAssemblyResult> results =
                    EdpaMultiInstanceAssembler.assemble(globalConfig(), globalDeepProps(),
                            singleInstance("iso-agent", cfg), null);

            assertEquals(1, results.size());
            assertNotNull(results.get(0).getMergedConfig());
            assertEquals(expectedMerged.getWorkspacePath(),
                    results.get(0).getMergedConfig().getWorkspacePath());
        }
    }

    // ===== 多实例 workspacePath 隔离 =====

    @Test
    @DisplayName("两实例 workspacePath 不同（装配期隔离）")
    void assemble_twoInstances_differentWorkspacePaths() {
        EdpaExtHandler.InitResult initResult1 = mockInitResult();
        EdpaExtHandler.InitResult initResult2 = mockInitResult();
        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "code-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "data-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult2);

            List<InstanceAssemblyResult> results =
                    EdpaMultiInstanceAssembler.assemble(globalConfig(), globalDeepProps(),
                            dualInstances("code-assistant", "data-assistant"), null);

            assertEquals(2, results.size());
            String ws1 = results.get(0).getMergedConfig().getWorkspacePath();
            String ws2 = results.get(1).getMergedConfig().getWorkspacePath();
            assertEquals("workspaces/code-assistant", ws1);
            assertEquals("workspaces/data-assistant", ws2);
            assertNotEquals(ws1, ws2);
        }
    }

    @Test
    @DisplayName("两实例均声明 workspace 时声明值隔离生效")
    void assemble_twoInstances_declaredWorkspaceIsolation() {
        EdpaExtHandler.InitResult initResult1 = mockInitResult();
        EdpaExtHandler.InitResult initResult2 = mockInitResult();
        try (MockedStatic<EdpaExtHandler> mocked = Mockito.mockStatic(EdpaExtHandler.class)) {
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "code-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult1);
            mocked.when(() -> EdpaExtHandler.performInit(
                    argThat(params -> params != null && "data-assistant".equals(params.getAgentName())), any()))
                    .thenReturn(initResult2);

            List<InstanceAssemblyResult> results =
                    EdpaMultiInstanceAssembler.assemble(globalConfig(), globalDeepProps(),
                            dualInstancesWithWorkspace(
                                    "code-assistant", "workspaces/code-ws",
                                    "data-assistant", "workspaces/data-ws"), null);

            assertEquals(2, results.size());
            String ws1 = results.get(0).getMergedConfig().getWorkspacePath();
            String ws2 = results.get(1).getMergedConfig().getWorkspacePath();
            assertEquals("workspaces/code-ws", ws1);
            assertEquals("workspaces/data-ws", ws2);
            assertNotEquals(ws1, ws2);
        }
    }
}
