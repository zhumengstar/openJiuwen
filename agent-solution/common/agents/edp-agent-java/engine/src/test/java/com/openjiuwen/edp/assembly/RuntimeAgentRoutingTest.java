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
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.hosting.HostedAgentRuntime;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.hosting.HostedIngressResolver.SelectionException;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/**
 * 阶段二缺口 P2-7: runtime agent_id 路由.
 *
 * <p>验证 HostedIngressResolver 按 agent_id 正确路由到对应实例的 handler：
 * <ul>
 *     <li>resolveOrDefault(null) → 默认实例</li>
 *     <li>resolveOrDefault(agentId) → 对应实例</li>
 *     <li>resolveOrDefault(无效格式) → 400 HOSTED_AGENT_INVALID</li>
 *     <li>resolveOrDefault(未知 agentId) → 404 HOSTED_AGENT_NOT_FOUND</li>
 *     <li>resolveQuery 重复参数 → 400</li>
 *     <li>不同 agentId 路由到不同 runtime 实例（handler 身份不同）</li>
 * </ul>
 *
 * <p>由于 HostedAgentRuntime 构造器和 HostedRuntimeCatalog.publish() 均为包级私有，
 * 本测试通过反射调用 publish()，并通过 Mockito mock HostedAgentRuntime（final 类）。</p>
 *
 * <p>对应验收项：ER-7 agent_id 路由 / AC-7 多实例路由 / P2-7 runtime agent_id 路由。</p>
 */
@DisplayName("P2-7: runtime agent_id 路由 — HostedIngressResolver 按 agentId 路由到正确实例")
class RuntimeAgentRoutingTest {
    private AgentHandler handlerAlpha;
    private AgentHandler handlerBeta;
    private HostedAgentRuntime runtimeAlpha;
    private HostedAgentRuntime runtimeBeta;
    private HostedRuntimeCatalog catalog;
    private HostedIngressResolver resolver;

    // ===== 默认路由 =====

    @Test
    @DisplayName("resolveOrDefault(null) → 返回默认实例 alpha")
    void resolveOrDefault_null_returnsDefault()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        HostedAgentRuntime result = resolver.resolveOrDefault(null);
        assertThat(result).isSameAs(runtimeAlpha);
    }

    @Test
    @DisplayName("catalog.defaultRuntime() → 返回默认实例 alpha")
    void catalogDefaultRuntime_returnsDefault()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThat(catalog.defaultRuntime()).isSameAs(runtimeAlpha);
    }

    @Test
    @DisplayName("catalog.defaultAgentId() → 返回 alpha")
    void catalogDefaultAgentId_returnsAlpha()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThat(catalog.defaultAgentId()).isEqualTo("alpha");
    }

    // ===== 按 agentId 路由 =====

    @Test
    @DisplayName("resolveOrDefault(alpha) → 返回 alpha 实例")
    void resolveOrDefault_alpha_returnsAlpha()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThat(resolver.resolveOrDefault("alpha")).isSameAs(runtimeAlpha);
    }

    @Test
    @DisplayName("resolveOrDefault(beta) → 返回 beta 实例")
    void resolveOrDefault_beta_returnsBeta()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThat(resolver.resolveOrDefault("beta")).isSameAs(runtimeBeta);
    }

    // ===== 不同 agentId 路由到不同实例 =====

    @Test
    @DisplayName("不同 agentId 路由到不同 runtime 实例")
    void differentAgentIds_routeToDifferentRuntimes()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        HostedAgentRuntime a = resolver.resolveOrDefault("alpha");
        HostedAgentRuntime b = resolver.resolveOrDefault("beta");
        assertThat(a).isNotSameAs(b);
        assertThat(a.agentId()).isEqualTo("alpha");
        assertThat(b.agentId()).isEqualTo("beta");
    }

    @Test
    @DisplayName("不同 agentId 路由到不同 handler 实例（身份隔离）")
    void differentAgentIds_routeToDifferentHandlers()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        HostedAgentRuntime a = resolver.resolveOrDefault("alpha");
        HostedAgentRuntime b = resolver.resolveOrDefault("beta");
        assertThat(a.handler()).isSameAs(handlerAlpha);
        assertThat(b.handler()).isSameAs(handlerBeta);
        assertThat(a.handler()).isNotSameAs(b.handler());
    }

    @Test
    @DisplayName("catalog.instances() 返回全部实例且保持注册顺序")
    void catalogInstances_returnsAllInOrder()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        List<HostedAgentRuntime> instances = catalog.instances();
        assertThat(instances).hasSize(2);
        assertThat(instances.get(0).agentId()).isEqualTo("alpha");
        assertThat(instances.get(1).agentId()).isEqualTo("beta");
    }

    // ===== 无效格式 → 400 =====

    @Test
    @DisplayName("resolveOrDefault(无效格式!) → 400 HOSTED_AGENT_INVALID")
    void resolveOrDefault_invalidFormat_throws400()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> resolver.resolveOrDefault("invalid-id!"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(400);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_INVALID");
                    }
                });
    }

    @Test
    @DisplayName("resolveOrDefault(含空格) → 400 HOSTED_AGENT_INVALID")
    void resolveOrDefault_withSpace_throws400()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> resolver.resolveOrDefault("has space"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(400);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_INVALID");
                    }
                });
    }

    @Test
    @DisplayName("resolveOrDefault(以数字开头后含特殊字符) → 400 HOSTED_AGENT_INVALID")
    void resolveOrDefault_specialChar_throws400()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> resolver.resolveOrDefault("agent@home"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(400);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_INVALID");
                    }
                });
    }

    // ===== 未知 agentId → 404 =====

    @Test
    @DisplayName("resolveOrDefault(unknown) → 404 HOSTED_AGENT_NOT_FOUND")
    void resolveOrDefault_unknown_throws404()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> resolver.resolveOrDefault("unknown"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(404);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_NOT_FOUND");
                    }
                });
    }

    @Test
    @DisplayName("catalog.resolve(unknown) → 404 HOSTED_AGENT_NOT_FOUND")
    void catalogResolve_unknown_throws404()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> catalog.resolve("nonexistent"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(404);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_NOT_FOUND");
                    }
                });
    }

    // ===== resolveQuery 参数校验 =====

    @Test
    @DisplayName("resolveQuery(null) → 返回默认实例")
    void resolveQuery_null_returnsDefault()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThat(resolver.resolveQuery(null)).isSameAs(runtimeAlpha);
    }

    @Test
    @DisplayName("resolveQuery(List.of(alpha)) → 返回 alpha 实例")
    void resolveQuery_singleValue_returnsCorresponding()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThat(resolver.resolveQuery(List.of("alpha"))).isSameAs(runtimeAlpha);
    }

    @Test
    @DisplayName("resolveQuery(List.of(beta)) → 返回 beta 实例")
    void resolveQuery_singleBeta_returnsBeta()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThat(resolver.resolveQuery(List.of("beta"))).isSameAs(runtimeBeta);
    }

    @Test
    @DisplayName("resolveQuery(List.of(alpha, alpha)) → 400（重复参数）")
    void resolveQuery_duplicate_throws400()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> resolver.resolveQuery(List.of("alpha", "alpha")))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(400);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_INVALID");
                    }
                });
    }

    @Test
    @DisplayName("resolveQuery(空列表) → 400（需恰好一个值）")
    void resolveQuery_emptyList_throws400()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> resolver.resolveQuery(List.of()))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(400);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_INVALID");
                    }
                });
    }

    @Test
    @DisplayName("resolveQuery(asList(alpha, null)) → 400（含 null 元素）")
    void resolveQuery_containsNull_throws400()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        setupPublishedCatalog();
        assertThatThrownBy(() -> resolver.resolveQuery(Arrays.asList("alpha", null)))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.status()).isEqualTo(400);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_INVALID");
                    }
                });
    }

    // ===== 合法 agentId 格式验证 =====

    @Test
    @DisplayName("resolveOrDefault(字母数字下划线连字符) → 正常路由")
    void resolveOrDefault_validFormat_routes()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        handlerAlpha = mock(AgentHandler.class);
        handlerBeta = mock(AgentHandler.class);

        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("agent_001", handlerAlpha)
                .add("agent-002", handlerBeta)
                .defaultAgent("agent_001")
                .build();

        runtimeAlpha = mock(HostedAgentRuntime.class);
        when(runtimeAlpha.agentId()).thenReturn("agent_001");
        when(runtimeAlpha.handler()).thenReturn(handlerAlpha);

        runtimeBeta = mock(HostedAgentRuntime.class);
        when(runtimeBeta.agentId()).thenReturn("agent-002");
        when(runtimeBeta.handler()).thenReturn(handlerBeta);

        catalog = new HostedRuntimeCatalog(definitions);
        Method publishMethod = HostedRuntimeCatalog.class.getDeclaredMethod("publish", List.class);
        publishMethod.setAccessible(true);
        publishMethod.invoke(catalog, List.of(runtimeAlpha, runtimeBeta));

        resolver = new HostedIngressResolver(catalog);

        assertThat(resolver.resolveOrDefault("agent_001")).isSameAs(runtimeAlpha);
        assertThat(resolver.resolveOrDefault("agent-002")).isSameAs(runtimeBeta);
    }

    // ===== 单实例路由 =====

    @Test
    @DisplayName("单实例 catalog → resolveOrDefault(null) 和 resolveOrDefault(唯一 ID) 返回同一实例")
    void singleInstance_routing() throws NoSuchMethodException, IllegalAccessException, InvocationTargetException {
        AgentHandler handler = mock(AgentHandler.class);
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("solo", handler)
                .defaultAgent("solo")
                .build();

        HostedAgentRuntime runtime = mock(HostedAgentRuntime.class);
        when(runtime.agentId()).thenReturn("solo");
        when(runtime.handler()).thenReturn(handler);

        catalog = new HostedRuntimeCatalog(definitions);
        Method publishMethod = HostedRuntimeCatalog.class.getDeclaredMethod("publish", List.class);
        publishMethod.setAccessible(true);
        publishMethod.invoke(catalog, List.of(runtime));

        resolver = new HostedIngressResolver(catalog);

        assertThat(resolver.resolveOrDefault(null)).isSameAs(runtime);
        assertThat(resolver.resolveOrDefault("solo")).isSameAs(runtime);
        assertThat(catalog.defaultAgentId()).isEqualTo("solo");
    }

    /**
     * 创建已 publish 的 catalog 和 resolver，含 alpha（默认）和 beta 两个实例。
     *
     * @throws NoSuchMethodException 当反射方法不存在时
     * @throws IllegalAccessException 当反射访问被拒绝时
     * @throws InvocationTargetException 当反射调用抛出异常时
     */
    private void setupPublishedCatalog()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        handlerAlpha = mock(AgentHandler.class);
        handlerBeta = mock(AgentHandler.class);

        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", handlerAlpha)
                .add("beta", handlerBeta)
                .defaultAgent("alpha")
                .build();

        runtimeAlpha = mock(HostedAgentRuntime.class);
        when(runtimeAlpha.agentId()).thenReturn("alpha");
        when(runtimeAlpha.handler()).thenReturn(handlerAlpha);

        runtimeBeta = mock(HostedAgentRuntime.class);
        when(runtimeBeta.agentId()).thenReturn("beta");
        when(runtimeBeta.handler()).thenReturn(handlerBeta);

        catalog = new HostedRuntimeCatalog(definitions);

        // 反射调用包级私有 publish()
        Method publishMethod = HostedRuntimeCatalog.class.getDeclaredMethod("publish", List.class);
        publishMethod.setAccessible(true);
        publishMethod.invoke(catalog, List.of(runtimeAlpha, runtimeBeta));

        resolver = new HostedIngressResolver(catalog);
    }
}
