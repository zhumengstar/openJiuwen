/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * AgentConfig 控制器字段测试（FEAT-031 §5.2）：既有 builder 路径不受影响，
 * controllerConfig / agentRuntimeConfig 设置后原样取回（同一引用）。
 *
 * @since 0.1.1
 */
class AgentConfigControllerFieldsTest {
    @Test
    void existingBuilderPathUnaffected() {
        AgentConfig config = AgentConfig.builder().id("a1").irPath("ir/a.json").build();
        assertThat(config.getId()).isEqualTo("a1");
        assertThat(config.getControllerConfig()).isNull();
        assertThat(config.getAgentRuntimeConfig()).isNull();
    }

    @Test
    void controllerFieldsRoundTrip() {
        ControllerConfig controllerConfig = new ControllerConfig();
        ControllerAgentRuntimeConfig runtime = ControllerAgentRuntimeConfig.builder()
                .agentVersion("0.6.0")
                .systemPromptTemplate("prompt")
                .context(Map.of("k", "v"))
                .memory(Map.of("store", "local"))
                .plugins(List.of(Map.of("id", "p1")))
                .mcps(List.of(Map.of("id", "m1")))
                .skillDir("/opt/skills")
                .skillInfos(List.of(Map.of("name", "s1")))
                .build();

        AgentConfig config = AgentConfig.builder()
                .id("a1")
                .controllerConfig(controllerConfig)
                .agentRuntimeConfig(runtime)
                .build();

        assertThat(config.getControllerConfig()).isSameAs(controllerConfig);
        assertThat(config.getAgentRuntimeConfig()).isSameAs(runtime);
        assertThat(config.getAgentRuntimeConfig().agentVersion()).isEqualTo("0.6.0");
        assertThat(config.getAgentRuntimeConfig().plugins()).hasSize(1);
    }
}
