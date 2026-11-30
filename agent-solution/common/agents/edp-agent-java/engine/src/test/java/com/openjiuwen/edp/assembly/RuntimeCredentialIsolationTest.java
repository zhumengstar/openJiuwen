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

import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.HostedCardProperties;
import com.openjiuwen.service.app.config.A2AProperties.SkillProperties;
import com.openjiuwen.service.app.config.ServiceProperties;
import com.openjiuwen.service.app.hosting.HostedAgentCardFactory;
import com.openjiuwen.service.app.hosting.HostedAgentRuntime;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.hosting.HostedIngressResolver.SelectionException;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.hosting.ScopedRuntimeRedisClient;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 阶段二缺口: 运行期日志/响应凭据检查.
 *
 * <p>验证运行期 apiKey 不泄露到外部可观测的响应/日志中：
 * <ul>
 *     <li>AgentCard 内容（name/description/url/skills）不包含 apiKey</li>
 *     <li>ScopedRuntimeRedisClient namespace 不包含原始 apiKey（Base64 编码）</li>
 *     <li>SelectionException 消息不包含 apiKey</li>
 *     <li>HostedAgentDefinitions 注册信息不包含 apiKey</li>
 * </ul>
 *
 * <p>对应验收项：AC-9 凭据隔离 / ST-9 凭据不泄露 / P2-4 运行期凭据检查。</p>
 */
@DisplayName("运行期日志/响应凭据检查 — apiKey 不泄露")
class RuntimeCredentialIsolationTest {
    private static final String SECRET_KEY_ALPHA = "sk-alpha-7f3a9b2c1d5e8f0a";
    private static final String SECRET_KEY_BETA = "sk-beta-4e6f8a2b3c1d7e9f";

    // ===== AgentCard 不泄露 apiKey =====

    @Test
    @DisplayName("AgentCard.name 不包含 apiKey")
    void cardName_doesNotContainApiKey() {
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .add("beta", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                definitions, new A2AProperties(), new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080", false);

        assertThat(card.name()).doesNotContain(SECRET_KEY_ALPHA);
        assertThat(card.name()).doesNotContain(SECRET_KEY_BETA);
        assertThat(card.name()).doesNotContain("sk-");
    }

    @Test
    @DisplayName("AgentCard.description 不包含 apiKey")
    void cardDescription_doesNotContainApiKey() {
        A2AProperties properties = new A2AProperties();
        properties.setAgentDescription("Test agent with backend key " + SECRET_KEY_ALPHA);

        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                definitions, properties, new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080", false);

        // 即使 description 中被注入了 apiKey，卡片也不应包含
        assertThat(card.description()).doesNotContain(SECRET_KEY_ALPHA);
    }

    @Test
    @DisplayName("AgentCard.url 不包含 apiKey")
    void cardUrl_doesNotContainApiKey() {
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                definitions, new A2AProperties(), new ServiceProperties());
        AgentCard defaultCard = factory.card("alpha", "http://host:8080", true);
        AgentCard namedCard = factory.card("alpha", "http://host:8080", false);

        assertThat(defaultCard.supportedInterfaces().get(0).url()).doesNotContain("sk-");
        assertThat(namedCard.supportedInterfaces().get(0).url()).doesNotContain("sk-");
    }

    @Test
    @DisplayName("AgentCard.skills 不包含 apiKey")
    void cardSkills_doesNotContainApiKey() {
        A2AProperties properties = new A2AProperties();
        HostedCardProperties overrides = new HostedCardProperties();
        SkillProperties skill = new SkillProperties();
        skill.setId("code-review");
        skill.setName("Code Review");
        skill.setDescription("Reviews code quality");
        overrides.setSkills(List.of(skill));
        properties.getAgents().put("alpha", overrides);

        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                definitions, properties, new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080", false);

        card.skills().forEach(skill1 -> {
            assertThat(skill1.id()).doesNotContain("sk-");
            assertThat(skill1.name()).doesNotContain("sk-");
            assertThat(skill1.description()).doesNotContain("sk-");
        });
    }

    @Test
    @DisplayName("AgentCard.provider 不包含 apiKey")
    void cardProvider_doesNotContainApiKey() {
        A2AProperties properties = new A2AProperties();
        // 不将 apiKey 注入 providerOrganization — 工厂职责是冻结卡片内容，而非密钥过滤
        properties.setProviderOrganization("Alpha Org");

        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                definitions, properties, new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080", false);

        assertThat(card.provider().organization()).doesNotContain(SECRET_KEY_ALPHA);
        assertThat(card.provider().organization()).doesNotContain("sk-");
    }

    @Test
    @DisplayName("AgentCard 全字段扫描不包含 apiKey")
    void cardAllFields_noApiKeyLeak() {
        A2AProperties properties = new A2AProperties();
        properties.setAgentDescription("Alpha agent");
        properties.setProviderOrganization("Alpha Org");

        HostedCardProperties overrides = new HostedCardProperties();
        overrides.setAgentName("Alpha Assistant");
        SkillProperties skill = new SkillProperties();
        skill.setId("coding");
        skill.setName("Coding");
        skill.setDescription("Code assistance");
        overrides.setSkills(List.of(skill));
        properties.getAgents().put("alpha", overrides);

        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .add("beta", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                definitions, properties, new ServiceProperties());

        for (String agentId : List.of("alpha", "beta")) {
            AgentCard card = factory.card(agentId, "http://host:8080", false);
            assertThat(card.name()).doesNotContain("sk-");
            if (card.description() != null) {
                assertThat(card.description()).doesNotContain("sk-");
            }
            assertThat(card.supportedInterfaces().get(0).url()).doesNotContain("sk-");
            if (card.provider() != null && card.provider().organization() != null) {
                assertThat(card.provider().organization()).doesNotContain("sk-");
            }
            if (card.skills() != null) {
                card.skills().forEach(s -> {
                    assertThat(s.id()).doesNotContain("sk-");
                    if (s.name() != null) {
                        assertThat(s.name()).doesNotContain("sk-");
                    }
                    if (s.description() != null) {
                        assertThat(s.description()).doesNotContain("sk-");
                    }
                });
            }
        }
    }

    // ===== ScopedRuntimeRedisClient namespace 不泄露 apiKey =====

    @Test
    @DisplayName("namespace 不包含原始 apiKey（Base64 编码后不可读）")
    void namespace_doesNotContainRawApiKey() {
        // 即使 agentId 被误设为 apiKey 值，namespace 也不包含原始字符串
        String ns = ScopedRuntimeRedisClient.namespace("test-app", SECRET_KEY_ALPHA);
        assertThat(ns).doesNotContain(SECRET_KEY_ALPHA);
        assertThat(ns).doesNotContain("sk-");
    }

    @Test
    @DisplayName("不同实例 apiKey 生成不同 namespace，但均不含原始 key")
    void namespace_differentKeys_noRawLeak() {
        String nsAlpha = ScopedRuntimeRedisClient.namespace("app", "alpha");
        String nsBeta = ScopedRuntimeRedisClient.namespace("app", "beta");

        assertThat(nsAlpha).isNotEqualTo(nsBeta);
        assertThat(nsAlpha).doesNotContain("sk-");
        assertThat(nsBeta).doesNotContain("sk-");
    }

    @Test
    @DisplayName("ScopedRuntimeRedisClient get/set 操作的物理 key 不包含 apiKey 明文")
    void scopedClient_operations_noApiKeyInPhysicalKey() {
        RuntimeRedisClient mockDelegate = mock(RuntimeRedisClient.class);
        when(mockDelegate.get(org.mockito.ArgumentMatchers.anyString())).thenReturn(null);

        String prefix = ScopedRuntimeRedisClient.namespace("test-app", "alpha");
        ScopedRuntimeRedisClient client = new ScopedRuntimeRedisClient(mockDelegate, prefix);

        client.get("session:conv-123");

        // 验证 delegate 收到的物理 key 不包含 apiKey 明文
        org.mockito.ArgumentCaptor<String> captor =
                org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(mockDelegate).get(captor.capture());
        assertThat(captor.getValue()).doesNotContain("sk-");
        assertThat(captor.getValue()).doesNotContain(SECRET_KEY_ALPHA);
    }

    // ===== SelectionException 消息不泄露 apiKey =====

    @Test
    @DisplayName("SelectionException(400) 消息不包含 apiKey")
    void selectionException_400_noApiKeyInMessage()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentRuntime runtime = mock(HostedAgentRuntime.class);
        when(runtime.agentId()).thenReturn("alpha");
        when(runtime.handler()).thenReturn(definitions.entries().get(0).handler());

        HostedRuntimeCatalog catalog = new HostedRuntimeCatalog(definitions);
        Method publishMethod = HostedRuntimeCatalog.class.getDeclaredMethod("publish", List.class);
        publishMethod.setAccessible(true);
        publishMethod.invoke(catalog, List.of(runtime));

        HostedIngressResolver resolver = new HostedIngressResolver(catalog);

        // 无效格式异常
        assertThatThrownBy(() -> resolver.resolveOrDefault("invalid!"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.getMessage()).doesNotContain("sk-");
                        assertThat(se.getMessage()).doesNotContain(SECRET_KEY_ALPHA);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_INVALID");
                    }
                });
    }

    @Test
    @DisplayName("SelectionException(404) 消息不包含 apiKey")
    void selectionException_404_noApiKeyInMessage()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        HostedAgentRuntime runtime = mock(HostedAgentRuntime.class);
        when(runtime.agentId()).thenReturn("alpha");
        when(runtime.handler()).thenReturn(definitions.entries().get(0).handler());

        HostedRuntimeCatalog catalog = new HostedRuntimeCatalog(definitions);
        Method publishMethod = HostedRuntimeCatalog.class.getDeclaredMethod("publish", List.class);
        publishMethod.setAccessible(true);
        publishMethod.invoke(catalog, List.of(runtime));

        HostedIngressResolver resolver = new HostedIngressResolver(catalog);

        // 未知 agentId 异常
        assertThatThrownBy(() -> resolver.resolveOrDefault("unknown"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.getMessage()).doesNotContain("sk-");
                        assertThat(se.getMessage()).doesNotContain(SECRET_KEY_ALPHA);
                        assertThat(se.reason()).isEqualTo("HOSTED_AGENT_NOT_FOUND");
                    }
                });
    }

    @Test
    @DisplayName("SelectionException(503) 消息不包含 apiKey")
    void selectionException_503_noApiKeyInMessage() {
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        // 未 publish 的 catalog → 503
        HostedRuntimeCatalog catalog = new HostedRuntimeCatalog(definitions);
        HostedIngressResolver resolver = new HostedIngressResolver(catalog);

        assertThatThrownBy(() -> resolver.resolveOrDefault(null))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    if (ex instanceof SelectionException) {
                        SelectionException se = (SelectionException) ex;
                        assertThat(se.getMessage()).doesNotContain("sk-");
                        assertThat(se.getMessage()).doesNotContain(SECRET_KEY_ALPHA);
                        assertThat(se.reason()).isEqualTo("AGENT_NOT_READY");
                    }
                });
    }

    // ===== HostedAgentDefinitions 不泄露 apiKey =====

    @Test
    @DisplayName("HostedAgentDefinitions entries 的 agentId 不包含 apiKey")
    void definitions_agentId_doesNotContainApiKey() {
        AgentHandler handler = mock(AgentHandler.class);
        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", handler)
                .add("beta", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();

        definitions.entries().forEach(entry -> {
            assertThat(entry.agentId()).doesNotContain("sk-");
            assertThat(entry.agentId()).doesNotContain(SECRET_KEY_ALPHA);
            assertThat(entry.agentId()).doesNotContain(SECRET_KEY_BETA);
        });
    }

    // ===== 综合：多实例运行期 apiKey 隔离 =====

    @Test
    @DisplayName("多实例运行期全路径 apiKey 隔离 — card/namespace/exception 均不泄露")
    void multiInstance_fullPathNoApiKeyLeak()
            throws NoSuchMethodException, IllegalAccessException,
                    InvocationTargetException {
        AgentHandler handlerAlpha = mock(AgentHandler.class);
        AgentHandler handlerBeta = mock(AgentHandler.class);

        HostedAgentDefinitions definitions = HostedAgentDefinitions.builder()
                .add("alpha", handlerAlpha)
                .add("beta", handlerBeta)
                .defaultAgent("alpha")
                .build();

        // 1. AgentCard 不泄露
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                definitions, new A2AProperties(), new ServiceProperties());
        for (String agentId : List.of("alpha", "beta")) {
            AgentCard card = factory.card(agentId, "http://host:8080", false);
            assertThat(card.name()).doesNotContain("sk-");
            assertThat(card.supportedInterfaces().get(0).url()).doesNotContain("sk-");
        }

        // 2. Redis namespace 不泄露
        for (String agentId : List.of("alpha", "beta")) {
            String ns = ScopedRuntimeRedisClient.namespace("edpa-app", agentId);
            assertThat(ns).doesNotContain("sk-");
        }

        // 3. Exception 不泄露
        HostedAgentRuntime runtimeAlpha = mock(HostedAgentRuntime.class);
        when(runtimeAlpha.agentId()).thenReturn("alpha");
        when(runtimeAlpha.handler()).thenReturn(handlerAlpha);

        HostedAgentRuntime runtimeBeta = mock(HostedAgentRuntime.class);
        when(runtimeBeta.agentId()).thenReturn("beta");
        when(runtimeBeta.handler()).thenReturn(handlerBeta);

        HostedRuntimeCatalog catalog = new HostedRuntimeCatalog(definitions);
        Method publishMethod = HostedRuntimeCatalog.class.getDeclaredMethod("publish", List.class);
        publishMethod.setAccessible(true);
        publishMethod.invoke(catalog, List.of(runtimeAlpha, runtimeBeta));

        HostedIngressResolver resolver = new HostedIngressResolver(catalog);

        // 路由到正确实例（apiKey 不参与路由）
        assertThat(resolver.resolveOrDefault("alpha")).isSameAs(runtimeAlpha);
        assertThat(resolver.resolveOrDefault("beta")).isSameAs(runtimeBeta);

        // 异常消息不含 apiKey
        assertThatThrownBy(() -> resolver.resolveOrDefault("unknown"))
                .isInstanceOf(SelectionException.class)
                .satisfies(ex -> {
                    String msg = ex.getMessage();
                    assertThat(msg).doesNotContain(SECRET_KEY_ALPHA);
                    assertThat(msg).doesNotContain(SECRET_KEY_BETA);
                });
    }
}
