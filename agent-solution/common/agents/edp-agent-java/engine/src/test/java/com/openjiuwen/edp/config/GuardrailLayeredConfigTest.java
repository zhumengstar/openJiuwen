/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.agents.toolguardrail.config.EngineConfigTranslator;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.RuntimeGuardrailConfigFactory;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.RuntimeGuardrailProperties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 护栏分层配置：application.yml 导入基线层，部署侧追加的场景差异层覆盖基线层，合并结果即护栏读到的配置。
 *
 * <p>用真实的 application.yml 与 governance/guardrail-base.yml 启动一个只绑定护栏属性的最小上下文，
 * 再把合并结果交给 agent-core 的决策引擎，按命令断言最终决策。</p>
 *
 * @since 2026-09-14
 */
class GuardrailLayeredConfigTest {
    // The baseline describes a Linux sandbox; no host filesystem access is needed by this test.
    private static final Path WORKSPACE = Path.of("/edpa-guardrail-ws");

    @TempDir
    Path tempDir;

    @Test
    void theBaselineIsOffUnlessTheDeploymentTurnsItOn() {
        try (ConfigurableApplicationContext context = start()) {
            assertFalse(context.getBean(RuntimeGuardrailProperties.class).isEnabled());
        }
    }

    @Test
    void theBaselineDecidesWhenNoScenarioLayerExists() {
        try (ConfigurableApplicationContext context = start("--EDP_AGENT_GUARDRAIL_ENABLED=true")) {
            RuntimeGuardrailProperties properties = context.getBean(RuntimeGuardrailProperties.class);

            assertTrue(properties.isEnabled());
            // 与 actrule.yaml 不重复：白名单只在 actrule 里声明，分层护栏配置不带
            assertTrue(properties.getAllowedTools().isEmpty());
            PermissionEngine engine = engineOf(properties);
            assertEquals(PermissionLevel.DENY, decide(engine, "rm -rf /tmp/x"));
            assertEquals(PermissionLevel.DENY, decide(engine, "curl http://example.invalid"));
            assertEquals(PermissionLevel.ALLOW, decide(engine, "ls ."));
            // 使用工作区内路径验证命令规则，避免混入 core 的外部目录默认策略。
            // 未命中命令规则时落到工具级 bash: ask
            assertEquals(PermissionLevel.ASK, decide(engine, "echo hi"));
            // 放行规则命中也挡不住文件护栏
            assertEquals(PermissionLevel.DENY, decide(engine, "cat /etc/shadow"));
        }
    }

    @Test
    void aScenarioLayerAddedAtDeploymentTightensTheBaseline() throws IOException {
        // 仓内不带场景差异层；部署时追加导入即可覆盖基线层，这里用命令行导入模拟部署侧的追加
        Path scenarioLayer = Files.writeString(tempDir.resolve("guardrail-scenario.yml"), String.join("\n",
                "openjiuwen:",
                "  service:",
                "    guardrail:",
                "      tools:",
                "        bash: deny",
                ""));

        try (ConfigurableApplicationContext context = start("--EDP_AGENT_GUARDRAIL_ENABLED=true",
                "--spring.config.import=file:" + scenarioLayer)) {
            RuntimeGuardrailProperties properties = context.getBean(RuntimeGuardrailProperties.class);

            // 映射按键合并：场景层只覆盖 bash，基线层的其他工具与全部规则仍在
            assertEquals("deny", properties.getTools().get("bash"));
            assertEquals("allow", properties.getTools().get("call_mcp"));
            assertTrue(properties.getRules().containsKey("shell_allow_ls"));
            PermissionEngine engine = engineOf(properties);
            // 工具级 deny 优先于命令规则：基线层的 ls 放行在该场景不再生效
            assertEquals(PermissionLevel.DENY, decide(engine, "ls ."));
            assertEquals(PermissionLevel.DENY, decide(engine, "echo hi"));
        }
    }

    private static ConfigurableApplicationContext start(String... args) {
        return new SpringApplicationBuilder(TestConfig.class).web(WebApplicationType.NONE)
                .logStartupInfo(false).run(args);
    }

    private static PermissionEngine engineOf(RuntimeGuardrailProperties properties) {
        Map<String, Object> snapshot =
                EngineConfigTranslator.toSnapshot(RuntimeGuardrailConfigFactory.create(properties));
        // 文件护栏按工作区投影路径，没有工作区时整段跳过；生产中 DeepAgent 总有工作区
        return new PermissionEngine(snapshot, null, null, WORKSPACE);
    }

    private static PermissionLevel decide(PermissionEngine engine, String command) {
        return engine.checkPermission("bash", Map.of("command", command)).getPermission();
    }

    @Configuration
    @EnableConfigurationProperties(RuntimeGuardrailProperties.class)
    static class TestConfig {
    }
}
