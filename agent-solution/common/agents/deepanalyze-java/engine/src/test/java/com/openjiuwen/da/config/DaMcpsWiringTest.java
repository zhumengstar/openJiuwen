/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.List;
import java.util.Map;

/**
 * mcps 配置面接线测试：yaml 配置节经 relaxed binding
 * 进 DaProperties.mcps，再经 DeepAgentConfig.mcps 送达 core（pending 注册进
 * AbilityManager，连接惰性到首次调用——无需真实 MCP/OpenAPI 服务在场）。
 *
 * @since 0.1.1
 */
class DaMcpsWiringTest {
    @Test
    void mcps_yamlSection_bindsToServerConfigList() {
        // Given：yaml 形态的 mcps 配置节（OpenAPI 外部服务形态 + params 透传）
        MapConfigurationPropertySource source = new MapConfigurationPropertySource(Map.of(
                "deepanalyze.mcps[0].server-name", "kb-service",
                "deepanalyze.mcps[0].server-path", "https://kb.example.com/openapi.json",
                "deepanalyze.mcps[0].client-type", "openapi",
                "deepanalyze.mcps[0].params.token", "x"));
        DaProperties properties = new DaProperties();
        // When：Spring relaxed binding
        Binder binder = new Binder(source);
        binder.bind("deepanalyze", Bindable.ofInstance(properties));
        // Then：绑定成 McpServerConfig 列表（snake/kebab 键名均可达）
        assertThat(properties.getMcps()).hasSize(1);
        McpServerConfig config = properties.getMcps().get(0);
        assertThat(config.getServerName()).isEqualTo("kb-service");
        assertThat(config.getServerPath()).isEqualTo("https://kb.example.com/openapi.json");
        assertThat(config.getClientType()).isEqualTo("openapi");
        assertThat(config.getParams()).containsEntry("token", "x");
    }

    @Test
    void mcps_configList_reachesCoreRegistration() {
        // Given：DeepAgentConfig 携带 mcps（DaEngineConfiguration.buildDeepAgentConfig 同款接线）
        McpServerConfig server = McpServerConfig.builder().serverName("kb-service")
                .serverPath("https://kb.example.com/openapi.json").clientType("openapi").build();
        // The factory now initializes eagerly. A deliberately invalid OpenAPI path
        // must fail during creation, proving the configured MCP reaches registration.
        assertThatThrownBy(() -> HarnessFactory.createDeepAgent(
                AgentCard.builder().id("da-mcps").name("da-mcps").build(),
                DeepAgentConfig.builder().mcps(List.of(server)).build(), null)).hasMessageContaining("openapi");
        }
}
