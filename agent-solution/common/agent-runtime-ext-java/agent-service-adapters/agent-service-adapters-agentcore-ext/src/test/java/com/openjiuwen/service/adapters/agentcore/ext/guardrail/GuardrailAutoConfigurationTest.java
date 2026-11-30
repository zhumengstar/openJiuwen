/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 总开关、配置绑定与 Bean 可覆盖。
 *
 * @since 0.1.1
 */
class GuardrailAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GuardrailAutoConfiguration.class, GuardrailDisabledNotice.class));

    @Test
    void theStartupLogStatesWhichWayTheSwitchIs() {
        // 缺省关闭不是错误，但必须在启动日志里看得见：部署检查项要从启动日志核对总开关。
        runner.run(context -> assertThat(context).hasSingleBean(GuardrailDisabledNotice.class));
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=false")
                .run(context -> assertThat(context).hasSingleBean(GuardrailDisabledNotice.class));
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(GuardrailDisabledNotice.class)
                        .hasSingleBean(GuardrailDeepAgentInstaller.class));
    }

    @Test
    void nothingIsCreatedWhenTheSwitchIsOff() {
        // 关掉总开关时整条链都不装，白名单闸门也一起不装——闸门是链的一环，不单设开关。
        runner.run(context -> assertThat(context).doesNotHaveBean(GuardrailDeepAgentInstaller.class)
                .doesNotHaveBean(GuardrailAuditDispatcher.class)
                .doesNotHaveBean(ToolGuardrailConfig.class));
    }

    @Test
    void theChainComesUpWhenTheSwitchIsOn() {
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(GuardrailDeepAgentInstaller.class)
                        .hasSingleBean(GuardrailAuditDispatcher.class)
                        .hasSingleBean(GuardrailAuditSink.class)
                        .hasSingleBean(ToolGuardrailConfig.class));
    }

    @Test
    void configurationBindsIntoTheGuardrailModel() {
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true",
                        "openjiuwen.service.guardrail.allowed-tools[0]=bash",
                        "openjiuwen.service.guardrail.defaults=ask",
                        "openjiuwen.service.guardrail.tools.bash=ask",
                        "openjiuwen.service.guardrail.rules.deny_rm.pattern=rm *",
                        "openjiuwen.service.guardrail.rules.deny_rm.action=deny",
                        "openjiuwen.service.guardrail.file-guard.shadow.path=/etc/shadow",
                        "openjiuwen.service.guardrail.file-guard.shadow.read=deny")
                .run(context -> {
                    ToolGuardrailConfig config = context.getBean(ToolGuardrailConfig.class);
                    assertThat(config.enabled()).isTrue();
                    assertThat(config.allowedTools()).containsExactly("bash");
                    assertThat(config.defaults()).isEqualTo("ask");
                    assertThat(config.tools()).containsEntry("bash", "ask");
                    assertThat(config.rules()).singleElement()
                            .satisfies(rule -> assertThat(rule.id()).isEqualTo("deny_rm"));
                    assertThat(config.fileGuard()).singleElement()
                            .satisfies(entry -> assertThat(entry.path()).isEqualTo("/etc/shadow"));
                });
    }

    @Test
    void anUnknownConfigurationKeyFailsStartup() {
        // 拼错的键静默不绑定，等于护栏比声明的更松或更严而无人知晓。
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true",
                        "openjiuwen.service.guardrail.file-guardd.shadow.read=deny")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void anInvalidDecisionValueFailsStartupAndNamesTheField() {
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true",
                        "openjiuwen.service.guardrail.tools.bash=maybe")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasMessageContaining("tools.bash"));
    }

    @Test
    void aHostSinkReplacesTheDefaultOne() {
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true")
                .withUserConfiguration(HostSinkConfiguration.class)
                .run(context -> assertThat(context.getBean(GuardrailAuditSink.class))
                        .isNotInstanceOf(LoggingGuardrailAuditSink.class));
    }

    /** 宿主自带落地实现时缺省实现让位。 */
    @Configuration(proxyBeanMethods = false)
    static class HostSinkConfiguration {
        @Bean
        GuardrailAuditSink hostSink() {
            return record -> {
            };
        }
    }

    @Test
    void rulesAreAMapSoLayersCanOverrideThemEntryByEntry() {
        // 列表在配置合并时是整体替换，低优先级层的条目会整体消失；映射才能逐条覆盖。
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true",
                        "openjiuwen.service.guardrail.rules.a.pattern=rm *",
                        "openjiuwen.service.guardrail.rules.a.action=deny",
                        "openjiuwen.service.guardrail.rules.b.pattern=ls *",
                        "openjiuwen.service.guardrail.rules.b.action=allow")
                .run(context -> assertThat(context.getBean(ToolGuardrailConfig.class).rules())
                        .extracting(rule -> rule.id()).containsExactlyInAnyOrder("a", "b"));
    }

    @Test
    void aPathUsedAsAMapKeyLosesItsSeparators() throws Exception {
        // 这条用例锁住护栏配置为什么把路径写成字段而不是键：YAML 加载器不给这类键加括号，
        // 绑定器随后吃掉分隔符，"/etc/shadow" 会变成 etcshadow，护栏守了个不存在的路径。
        String yaml = "openjiuwen:\n  service:\n    guardrail:\n      enabled: true\n"
                + "      file-guard:\n        \"/etc/shadow\":\n          read: deny\n";
        List<PropertySource<?>> sources = new YamlPropertySourceLoader().load("probe",
                new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));
        EnumerablePropertySource<?> source = (EnumerablePropertySource<?>) sources.get(0);

        assertThat(source.getPropertyNames())
                .contains("openjiuwen.service.guardrail.file-guard./etc/shadow.read")
                .doesNotContain("openjiuwen.service.guardrail.file-guard[/etc/shadow].read");
    }

    @Test
    void aFileGuardEntryWithoutAPathFailsStartupAndSaysWhy() {
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true",
                        "openjiuwen.service.guardrail.file-guard.shadow.read=deny")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasMessageContaining("file-guard.shadow.path"));
    }

    @Test
    void aRuleWithoutAToolListFallsBackToTheShell() {
        runner.withPropertyValues("openjiuwen.service.guardrail.enabled=true",
                        "openjiuwen.service.guardrail.rules.a.pattern=rm *",
                        "openjiuwen.service.guardrail.rules.a.action=deny")
                .run(context -> assertThat(context.getBean(ToolGuardrailConfig.class).rules())
                        .singleElement().satisfies(rule -> assertThat(rule.tools())
                                .isEqualTo(List.of("bash"))));
    }
}
