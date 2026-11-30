/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.skill.SkillOperation;
import com.moaagent.agent.skill.SkillSchema;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.util.Map;

/**
 * 验证 NativeSkillProperties 的行为及回归场景。
 *
 * @since 0.1.0
 */
class NativeSkillPropertiesTest {
    @Test
    void directConstructionRequiresAnExplicitSandboxServerId() {
        assertThatThrownBy(() -> new NativeSkillProperties("skill-agent", "target/workspace", "assets", "entry",
                20, 30, Map.of(), null, Map.of())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sandbox-server-id");
        assertThatThrownBy(() -> new NativeSkillProperties("skill-agent", "target/workspace", "assets", "entry",
                20, 30, Map.of(), " ", Map.of())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sandbox-server-id");
        assertThat(new NativeSkillProperties("skill-agent", "target/workspace", "assets", "entry",
                20, 30, Map.of(), "default", Map.of()).sandboxServerId()).isEqualTo("default");
    }

    @Test
    void applicationDefaultsToRuntimeSandboxServerReference() {
        var environment = com.moaagent.support.ApplicationTestProperties.environment();
        var properties = Binder.get(environment).bind("moa.skill-agent", NativeSkillProperties.class).get();
        assertThat(properties.sandboxServerId()).isEqualTo("default");
        assertThat(properties.definitions()).isEmpty();
        assertThat(properties.root()).isNullOrEmpty();
        assertThat(properties.operations()).isEmpty();
        assertThat(environment.getProperty("moa.skill-agent.enabled", Boolean.class, false)).isFalse();
        environment.getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                "moa.skill-agent.sandbox-server-id", "skill")));
        var overridden = Binder.get(environment).bind("moa.skill-agent", NativeSkillProperties.class).get();
        assertThat(overridden.sandboxServerId()).isEqualTo("skill");
    }

    @Test
    void acceptsMultipleDefinitionsWithoutSingleResources() {
        var environment = com.moaagent.support.ApplicationTestProperties.environment();
        environment.getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                "moa.skill-agent.definitions.first.root", "assets/first",
                "moa.skill-agent.definitions.first.entry", "entry",
                "moa.skill-agent.definitions.first.max-iterations", "20",
                "moa.skill-agent.definitions.second.root", "assets/second",
                "moa.skill-agent.definitions.second.entry", "entry")));
        var properties = Binder.get(environment).bind("moa.skill-agent", NativeSkillProperties.class).get();
        assertThat(properties.effectiveDefinitions()).containsOnlyKeys("first", "second");
        assertThat(properties.effectiveDefinitions().get("first").root()).isEqualTo("assets/first");
        assertThat(properties.effectiveDefinitions().get("first").maxIterations()).isEqualTo(20);
        assertThat(properties.effectiveDefinitions().get("second").root()).isEqualTo("assets/second");
        assertThat(properties.effectiveDefinitions().get("second").maxIterations()).isEqualTo(100);
        assertThat(properties.root()).isNullOrEmpty();
    }

    @Test
    void applicationBindsSingleDefinitionEnvironment() {
        var environment = com.moaagent.support.ApplicationTestProperties.environment();
        environment.getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                "SKILL_AGENT_ID", "local-venue", "SKILL_ASSET_ROOT", "assets/example/skills",
                "SKILL_ENTRY", "entry", "SKILL_AGENT_WORKSPACE", "venue-workspace")));
        var properties = Binder.get(environment).bind("moa.skill-agent", NativeSkillProperties.class).get();
        assertThat(properties.definitions()).isEmpty();
        assertThat(properties.effectiveDefinitions()).containsOnlyKeys("local-venue");
        var definition = properties.effectiveDefinitions().get("local-venue");
        assertThat(definition.root()).isEqualTo("assets/example/skills");
        assertThat(definition.entry()).isEqualTo("entry");
        assertThat(definition.workspace()).isEqualTo("venue-workspace");
    }

    @Test
    void rejectsSingleEnvironmentWithNamedDefinitions() {
        var environment = com.moaagent.support.ApplicationTestProperties.environment();
        environment.getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                "SKILL_ASSET_ROOT", "assets/example/skills",
                "moa.skill-agent.definitions.other.root", "assets/other",
                "moa.skill-agent.definitions.other.entry", "entry")));
        var properties = Binder.get(environment).bind("moa.skill-agent", NativeSkillProperties.class).get();
        assertThatThrownBy(properties::effectiveDefinitions).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不可混用");
    }

    @Test
    void localSkillCanBeEnabledFromDeployment() {
        var environment = com.moaagent.support.ApplicationTestProperties.environment();
        environment.getPropertySources().addFirst(new MapPropertySource("deployment", Map.of("SKILL_AGENT_ENABLED",
                "true")));
        assertThat(environment.getProperty("moa.skill-agent.enabled", Boolean.class)).isTrue();
    }

    @Test
    void documentedDeploymentYamlBindsOperationContracts() throws Exception {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("fixture", Map.of(
                "SKILL_ASSET_ROOT", "target/assets", "MOA_SANDBOX_SERVER_ID", "skill",
                "RECOMMEND_WORKFLOW_INTENT", "推荐", "RESERVE_WORKFLOW_INTENT", "预订")));
        new YamlPropertySourceLoader().load("documented", new
                FileSystemResource("docs/examples/native-skill/skill-local.yml"))
                .forEach(source -> environment.getPropertySources().addLast(source));
        var properties = Binder.get(environment).bind("moa.skill-agent", NativeSkillProperties.class).get();
        var definition = properties.effectiveDefinitions().get("skill-agent");
        assertThat(definition.entry()).isEqualTo("entry");
        var assets = new com.moaagent.agent.skill.SkillAssets("docs/examples/native-skill", "entry");
        var recommend = definition.operations().get("recommend").resolveContract(assets);
        var reserve = definition.operations().get("reserve").resolveContract(assets);
        assertThat(recommend.type()).isEqualTo(SkillOperation.Type.A2A);
        assertThat(recommend.resultScript()).isNull();
        assertThat(recommend.outputSchema()).containsKey("properties");
        SkillSchema.validate(recommend.outputSchema(), Map.of("options", java.util.List.of(
                Map.of("option_id", "option-1", "name", "安静会议室"))));
        assertThat(recommend.inputSchema())
                .containsEntry("properties", Map.of()).containsEntry("required", java.util.List.of());
        assertThat(reserve.confirmationRequired()).isTrue();
        assertThat(reserve.intent()).isEqualTo("预订");
        assertThat(reserve.summarySchema())
                .containsEntry("type", "object");
        var schema = reserve.inputSchema();
        SkillSchema.validate(schema, Map.of("option_id", "option-1", "duration", "50"));
        assertThatThrownBy(() -> SkillSchema.validate(schema, Map.of("duration", "50")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SkillSchema.validate(schema, Map.of("option_id", "option-1", "duration", "50",
                "extra", "bad")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fixedArgumentsStayInRuntimeSchemaButAreRemovedFromModelSchema() {
        Map<String, Object> inputSchema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "action", Map.of("type", "string", "enum", java.util.List.of("capacity")),
                        "duration", Map.of("type", "string")),
                "required", java.util.List.of("action", "duration"),
                "additionalProperties", false);
        Map<String, Object> outputSchema = Map.of(
                "type", "object", "properties", Map.of(), "required", java.util.List.of(),
                "additionalProperties", false);
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "固定动作", null, null, null,
                null, "script.py", inputSchema, outputSchema, Map.of(), false, true, 1, null,
                Map.of(), Map.of("action", "capacity"), false, null);

        Map<?, ?> runtimeProperties = (Map<?, ?>) operation.inputSchema().get("properties");
        Map<?, ?> modelProperties = (Map<?, ?>) operation.modelInputSchema().get("properties");
        assertThat(runtimeProperties.containsKey("action")).isTrue();
        assertThat(modelProperties.containsKey("action")).isFalse();
        assertThat(modelProperties.containsKey("duration")).isTrue();
        SkillSchema.validate(operation.inputSchema(), Map.of("action", "capacity", "duration", "50"));
        assertThatThrownBy(() -> SkillSchema.validate(operation.inputSchema(),
                Map.of("action", "other", "duration", "50")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void externalContractValidatesBindingsAndFixedArgumentsAfterLoading() throws Exception {
        var assets = new com.moaagent.agent.skill.SkillAssets("docs/examples/native-skill", "entry");
        var operation = new SkillOperation(SkillOperation.Type.A2A, "external", "workspace", "reserve", "reserve",
                null, null, null, null, Map.of(), false, false, 1, null,
                Map.of("option_id", new com.moaagent.agent.skill.SkillResultBinding("select", "/option_id")),
                Map.of("duration", "50"), false, null, null, "contracts/reserve.yml");
        var resolved = operation.resolveContract(assets);
        assertThat(resolved.modelInputSchema().get("properties")).isEqualTo(Map.of());
        SkillSchema.validate(resolved.inputSchema(), Map.of("option_id", "P1", "duration", "50"));

        var invalid = new SkillOperation(SkillOperation.Type.A2A, "invalid", "workspace", "reserve", "reserve",
                null, null, null, null, Map.of(), false, false, 1, null, Map.of(),
                Map.of("duration", 50), false, null, null, "contracts/reserve.yml");
        assertThatThrownBy(() -> invalid.resolveContract(assets)).isInstanceOf(IllegalArgumentException.class);
        var missingField = new SkillOperation(SkillOperation.Type.A2A, "missing", "workspace", "reserve", "reserve",
                null, null, null, null, Map.of(), false, false, 1, null,
                Map.of("unknown", new com.moaagent.agent.skill.SkillResultBinding("select", "/value")),
                Map.of(), false, null, null, "contracts/reserve.yml");
        assertThatThrownBy(() -> missingField.resolveContract(assets)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void scriptOperationCannotSucceedWithoutAnExecutionImplementation() {
        assertThatThrownBy(() -> new SkillOperation(SkillOperation.Type.SCRIPT, "missing", null, null, null,
                null, null, null, null, Map.of(), false, true, 1, null, Map.of(), Map.of(), false, null, null,
                "contracts/reserve.yml"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SCRIPT 操作缺少执行实现");
    }
}
