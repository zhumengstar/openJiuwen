/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.guardrail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.edp.config.ActRuleConfig;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailDeepAgentInstaller;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.RuntimeGuardrailProperties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * 白名单只在 actrule.yaml 声明一次，由本 Agent 交给护栏闸门。
 *
 * @since 2026-09-14
 */
class EdpaGuardrailConfigTest {
    private static final List<String> ACTRULE_TOOLS = List.of("bash", "skill_tool", "call_mcp");

    @Test
    void theGateGetsTheActruleToolListAndTheLayeredDecisionsStay() {
        RuntimeGuardrailProperties properties = layered();

        ToolGuardrailConfig config = EdpaGuardrailConfig.create(properties, actrule(ACTRULE_TOOLS));

        assertEquals(ACTRULE_TOOLS, config.allowedTools());
        assertTrue(config.enabled());
        assertEquals("allow", config.defaults());
        assertEquals(Map.of("bash", "ask"), config.tools());
    }

    @Test
    void aToolListInTheGuardrailConfigurationIsRejected() {
        // 两处各写一份，一旦不一致就会"模型看得见、调用被闸门拒"，所以护栏配置里写白名单直接启动失败。
        RuntimeGuardrailProperties properties = layered();
        properties.setAllowedTools(List.of("bash"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> EdpaGuardrailConfig.create(properties, actrule(ACTRULE_TOOLS)));

        assertTrue(failure.getMessage().contains("allowed-tools"));
    }

    @Test
    void withoutAnActruleToolListTheGateIsUnconstrained() {
        assertTrue(EdpaGuardrailConfig.create(layered(), null).allowedTools().isEmpty());
    }

    @Test
    void theRuntimeDefaultStepsAsideForThisAgentsConfiguration() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(GuardrailAutoConfiguration.class))
                .withUserConfiguration(AgentConfiguration.class)
                .withPropertyValues("openjiuwen.service.guardrail.enabled=true")
                .run(context -> {
                    assertEquals(ACTRULE_TOOLS, context.getBean(ToolGuardrailConfig.class).allowedTools());
                    assertEquals(1, context.getBeansOfType(GuardrailDeepAgentInstaller.class).size());
                });
    }

    private static RuntimeGuardrailProperties layered() {
        RuntimeGuardrailProperties properties = new RuntimeGuardrailProperties();
        properties.setEnabled(true);
        properties.setDefaults("allow");
        properties.setTools(Map.of("bash", "ask"));
        return properties;
    }

    private static ActRuleConfig actrule(List<String> tools) {
        ActRuleConfig actrule = new ActRuleConfig();
        actrule.setAllowedTools(tools);
        return actrule;
    }

    @Configuration(proxyBeanMethods = false)
    static class AgentConfiguration {
        @Bean
        ToolGuardrailConfig edpaToolGuardrailConfig(RuntimeGuardrailProperties properties) {
            return EdpaGuardrailConfig.create(properties, actrule(ACTRULE_TOOLS));
        }
    }
}
