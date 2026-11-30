/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.script;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.skill.environment.ScriptEnvironmentBinding;
import com.moaagent.agent.skill.environment.ScriptEnvironmentContext.Stage;
import com.moaagent.agent.skill.environment.ScriptEnvironmentContext;
import com.moaagent.runtime.skill.NativeSkillProperties;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 验证 ScriptEnvironmentConfiguration 的行为及回归场景。
 *
 * @since 0.1.0
 */
class ScriptEnvironmentConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ScriptEnvironmentConfiguration.class))
            .withPropertyValues("moa.skill-agent.enabled=true", "private.service.token=first",
                    "UNRELATED_SECRET=unrelated");

    @Test
    void defaultProviderReadsReferencesFromCurrentProperties() {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ScriptEnvironmentProvider.class);
            var provider = context.getBean(ScriptEnvironmentProvider.class);
            var request = new ScriptEnvironmentContext("read", Stage.RESULT_SCRIPT, Map.of(
                    "SERVICE_TOKEN", new ScriptEnvironmentBinding("private.service.token", true),
                    "OPTIONAL_URL", new ScriptEnvironmentBinding("missing.url", false)));
            assertThat(provider.resolve(request)).containsExactlyInAnyOrderEntriesOf(Map.of("SERVICE_TOKEN", "first"));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("updated", Map
                    .of("private.service.token", "second")));
            assertThat(provider.resolve(request)).containsExactlyInAnyOrderEntriesOf(Map.of("SERVICE_TOKEN", "second"));
        });
    }

    @Test
    void businessProviderReplacesDefaultWithoutPrimaryOrBeanOverriding() {
        ScriptEnvironmentProvider business = context -> Map.of("SERVICE_TOKEN", "business");
        runner.withBean(ScriptEnvironmentProvider.class, () -> business).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ScriptEnvironmentProvider.class);
            assertThat(context.getBean(ScriptEnvironmentProvider.class)).isSameAs(business);
        });
        runner.withPropertyValues("moa.skill-agent.enabled=false").run(context ->
                assertThat(context).doesNotHaveBean(ScriptEnvironmentProvider.class));
    }

    @Test
    void yamlBindsCaseSensitiveEnvironmentNamesStagesAndRequiredDefault() throws Exception {
        var environment = com.moaagent.support.ApplicationTestProperties.environment();
        String yaml = """
                moa:
                  skill-agent:
                    operations:
                      compute:
                        type: SCRIPT
                        title: 测试
                        before-script: precheck.py
                        result-script: execute.py
                        max-calls: 3
                        input-schema: {type: object, properties: {value: {type: string}}, additionalProperties: false}
                        output-schema: {type: object, properties: {value: {type: string}}, additionalProperties: fa\
                lse}
                        script-environment:
                          before-script:
                            SERVICE_POLICY: {ref: service.policy}
                          result-script:
                            SERVICE_TOKEN: {ref: service.token}
                            SERVICE_STANDBY: {ref: service.standby, required: false}
                """;
        new YamlPropertySourceLoader().load("bindings", new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)))
                .forEach(source -> environment.getPropertySources().addFirst(source));
        var operation = Binder.get(environment).bind("moa.skill-agent", NativeSkillProperties.class).get()
                .operations().get("compute");
        assertThat(operation.scriptEnvironment().beforeScript()).containsOnlyKeys("SERVICE_POLICY");
        assertThat(operation.scriptEnvironment().resultScript()).containsOnlyKeys("SERVICE_TOKEN", "SERVICE_STANDBY");
        assertThat(operation.scriptEnvironment().resultScript().get("SERVICE_TOKEN").required()).isTrue();
        assertThat(operation.scriptEnvironment().resultScript().get("SERVICE_STANDBY").required()).isFalse();
        assertThatThrownBy(() -> new com.moaagent.agent.skill.SkillOperation(operation.type(), operation.title(),
                null, null, null,
                null, operation.resultScript(), operation.inputSchema(), operation.outputSchema(), Map.of(), false,
                        false, 3,
                operation.scriptEnvironment())).hasMessageContaining("before-script");
    }
}
