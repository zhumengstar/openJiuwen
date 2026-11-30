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

import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.HostedCardProperties;
import com.openjiuwen.service.app.config.A2AProperties.SkillProperties;
import com.openjiuwen.service.app.config.ServiceProperties;
import com.openjiuwen.service.app.hosting.HostedAgentCardFactory;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * 阶段二缺口: A2A 卡片运行期验证（name/skills/URL 路径）.
 *
 * <p>验证 HostedAgentCardFactory 在运行期生成的 AgentCard 内容：
 * <ul>
 *     <li>name = 实例名（无 override 时）或 override 值</li>
 *     <li>skills = 声明的技能列表</li>
 *     <li>URL 路径：默认入口 /a2a，命名入口 /a2a/agents/{agentId}</li>
 *     <li>卡片内容冻结：构造后修改 override 不影响已生成的卡片</li>
 *     <li>无 id 字段：使用 name 而非 id 标识</li>
 * </ul>
 *
 * <p>对应验收项：AC-10 实例卡片内容 / AC-11 实例级身份标识 / ST-5 实例卡片真实性 /
 * ST-6 实例级身份标识 / P2-5 A2A 卡片 skills / P2-6 A2A 卡片 name/URL。</p>
 */
@DisplayName("A2A 卡片运行期验证 — name/skills/URL 路径")
class RuntimeAgentCardTest {
    // ===== name 验证 =====
    @Test
    @DisplayName("卡片 name = agentId（无 override 时）")
    void cardName_defaultsToAgentId() {
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080", false);
        assertThat(card.name()).isEqualTo("alpha");
    }

    @Test
    @DisplayName("卡片 name = override 值（有 agent-name 配置时）")
    void cardName_usesOverride() {
        A2AProperties properties = new A2AProperties();
        HostedCardProperties overrides = new HostedCardProperties();
        overrides.setAgentName("Alpha Assistant");
        properties.getAgents().put("alpha", overrides);

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080", false);
        assertThat(card.name()).isEqualTo("Alpha Assistant");
    }

    @Test
    @DisplayName("不同实例卡片 name 不同")
    void cardName_differsBetweenInstances() {
        A2AProperties properties = new A2AProperties();
        HostedCardProperties alphaOverrides = new HostedCardProperties();
        alphaOverrides.setAgentName("Code Assistant");
        HostedCardProperties betaOverrides = new HostedCardProperties();
        betaOverrides.setAgentName("Data Assistant");
        properties.getAgents().put("alpha", alphaOverrides);
        properties.getAgents().put("beta", betaOverrides);

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        assertThat(factory.card("alpha", "http://host", false).name()).isEqualTo("Code Assistant");
        assertThat(factory.card("beta", "http://host", false).name()).isEqualTo("Data Assistant");
    }

    // ===== URL 路径验证 =====

    @Test
    @DisplayName("默认入口 URL 路径 = /a2a")
    void cardUrl_defaultEntry_isA2aPath() {
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080/app", true);
        assertThat(card.supportedInterfaces().get(0).url()).isEqualTo("http://host:8080/app/a2a");
    }

    @Test
    @DisplayName("命名入口 URL 路径 = /a2a/agents/{agentId}")
    void cardUrl_namedEntry_isAgentsPath() {
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), new ServiceProperties());
        AgentCard card = factory.card("beta", "http://host:8080/app", false);
        assertThat(card.supportedInterfaces().get(0).url()).isEqualTo("http://host:8080/app/a2a/agents/beta");
    }

    @Test
    @DisplayName("publicUrl 配置时 URL 使用 publicUrl 而非请求 URL")
    void cardUrl_usesPublicUrlWhenConfigured() {
        A2AProperties properties = new A2AProperties();
        properties.setPublicUrl("https://public.example.com/proxy/");
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());

        AgentCard defaultCard = factory.card("alpha", "http://internal:8080", true);
        assertThat(defaultCard.supportedInterfaces().get(0).url())
                .isEqualTo("https://public.example.com/proxy/a2a");

        AgentCard namedCard = factory.card("beta", "http://internal:8080", false);
        assertThat(namedCard.supportedInterfaces().get(0).url())
                .isEqualTo("https://public.example.com/proxy/a2a/agents/beta");
    }

    @Test
    @DisplayName("supportedInterfaces 包含 JSONRPC 协议绑定")
    void cardSupportedInterfaces_containsJsonRpc() {
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host:8080", true);
        List<AgentInterface> interfaces = card.supportedInterfaces();
        assertThat(interfaces).hasSize(1);
        assertThat(interfaces.get(0).protocolBinding()).isEqualTo("JSONRPC");
        assertThat(interfaces.get(0).url()).isEqualTo("http://host:8080/a2a");
    }

    // ===== skills 验证 =====

    @Test
    @DisplayName("卡片 skills = 声明的技能列表")
    void cardSkills_reflectDeclaredSkills() {
        A2AProperties properties = new A2AProperties();
        HostedCardProperties overrides = new HostedCardProperties();
        SkillProperties skill1 = new SkillProperties();
        skill1.setId("code-review");
        skill1.setName("Code Review");
        skill1.setDescription("Reviews code quality");
        SkillProperties skill2 = new SkillProperties();
        skill2.setId("debug");
        skill2.setName("Debug Assistant");
        skill2.setDescription("Helps debug issues");
        overrides.setSkills(List.of(skill1, skill2));
        properties.getAgents().put("alpha", overrides);

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host", false);
        assertThat(card.skills()).hasSize(2);
        assertThat(card.skills().get(0).id()).isEqualTo("code-review");
        assertThat(card.skills().get(0).name()).isEqualTo("Code Review");
        assertThat(card.skills().get(1).id()).isEqualTo("debug");
        assertThat(card.skills().get(1).name()).isEqualTo("Debug Assistant");
    }

    @Test
    @DisplayName("无 skills 声明时卡片 skills 为空")
    void cardSkills_emptyWhenNotDeclared() {
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), new ServiceProperties());
        AgentCard card = factory.card("alpha", "http://host", false);
        assertThat(card.skills()).isEmpty();
    }

    @Test
    @DisplayName("不同实例 skills 不同")
    void cardSkills_differsBetweenInstances() {
        A2AProperties properties = new A2AProperties();
        HostedCardProperties alphaOverrides = new HostedCardProperties();
        SkillProperties alphaSkill = new SkillProperties();
        alphaSkill.setId("coding");
        alphaSkill.setName("Coding");
        alphaSkill.setDescription("Coding skill");
        alphaOverrides.setSkills(List.of(alphaSkill));
        properties.getAgents().put("alpha", alphaOverrides);

        HostedCardProperties betaOverrides = new HostedCardProperties();
        SkillProperties betaSkill = new SkillProperties();
        betaSkill.setId("analysis");
        betaSkill.setName("Data Analysis");
        betaSkill.setDescription("Data analysis skill");
        betaOverrides.setSkills(List.of(betaSkill));
        properties.getAgents().put("beta", betaOverrides);

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        assertThat(factory.card("alpha", "http://host", false).skills()).hasSize(1);
        assertThat(factory.card("alpha", "http://host", false).skills().get(0).id()).isEqualTo("coding");
        assertThat(factory.card("beta", "http://host", false).skills()).hasSize(1);
        assertThat(factory.card("beta", "http://host", false).skills().get(0).id()).isEqualTo("analysis");
    }

    // ===== 内容冻结验证 =====

    @Test
    @DisplayName("卡片内容冻结 — 构造后修改 override 不影响已生成的卡片")
    void cardContent_frozenAfterConstruction() {
        A2AProperties properties = new A2AProperties();
        HostedCardProperties overrides = new HostedCardProperties();
        overrides.setAgentName("Original Name");
        List<String> modes = new ArrayList<>(List.of("text", "text/plain"));
        overrides.setDefaultOutputModes(modes);
        properties.getAgents().put("alpha", overrides);

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());

        // 修改 override
        overrides.setAgentName("Mutated Name");
        modes.clear();

        // 已冻结的卡片不受影响
        AgentCard card = factory.card("alpha", "http://host", false);
        assertThat(card.name()).isEqualTo("Original Name");
        assertThat(card.defaultOutputModes()).containsExactly("text", "text/plain");
    }

    // ===== unknown agent 验证 =====

    @Test
    @DisplayName("card(unknownAgentId) → IllegalArgumentException")
    void cardUnknownAgent_throwsIllegalArgument() {
        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), new A2AProperties(), new ServiceProperties());
        assertThatThrownBy(() -> factory.card("unknown", "http://host", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown hosted agent");
    }

    // ===== provider 验证 =====

    @Test
    @DisplayName("卡片 provider 反映 per-instance override")
    void cardProvider_reflectsOverride() {
        A2AProperties properties = new A2AProperties();
        properties.setProviderOrganization("Global Org");
        HostedCardProperties overrides = new HostedCardProperties();
        overrides.setProviderOrganization("Alpha Org");
        properties.getAgents().put("alpha", overrides);

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());
        assertThat(factory.card("alpha", "http://host", false).provider().organization()).isEqualTo("Alpha Org");
        assertThat(factory.card("beta", "http://host", false).provider().organization()).isEqualTo("Global Org");
    }

    // ===== capabilities 验证 =====

    @Test
    @DisplayName("卡片 capabilities 反映 streaming/push 覆盖")
    void cardCapabilities_reflectOverrides() {
        A2AProperties properties = new A2AProperties();
        properties.setStreaming(true);
        properties.setPushNotifications(true);

        HostedCardProperties alphaOverrides = new HostedCardProperties();
        alphaOverrides.setStreaming(false);
        properties.getAgents().put("alpha", alphaOverrides);

        HostedCardProperties betaOverrides = new HostedCardProperties();
        betaOverrides.setPushNotifications(false);
        properties.getAgents().put("beta", betaOverrides);

        HostedAgentCardFactory factory = new HostedAgentCardFactory(
                createDefinitions(), properties, new ServiceProperties());

        // alpha: streaming=false (override), push=true (global)
        assertThat(factory.card("alpha", "http://host", false).capabilities().streaming()).isFalse();
        assertThat(factory.card("alpha", "http://host", false).capabilities().pushNotifications()).isTrue();

        // beta: streaming=true (global), push=false (override)
        assertThat(factory.card("beta", "http://host", false).capabilities().streaming()).isTrue();
        assertThat(factory.card("beta", "http://host", false).capabilities().pushNotifications()).isFalse();
    }

    private HostedAgentDefinitions createDefinitions() {
        return HostedAgentDefinitions.builder()
                .add("alpha", mock(AgentHandler.class))
                .add("beta", mock(AgentHandler.class))
                .defaultAgent("alpha")
                .build();
    }
}
