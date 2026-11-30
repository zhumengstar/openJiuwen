/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.assembly.compression.DaCompressionPromptRail;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 工具配置与结构化输出的回归测试，覆盖压缩关态、会话工作区、输入校验及编排工具默认值。
 */
class DaToolConfigurationAndValidationTest {
    @TempDir
    Path baseRoot;

    @BeforeEach
    void bindSession() {
        DaToolContextHolder.set(new DaToolContext("session-test", "t", List.of()));
    }

    @AfterEach
    void unbindSession() {
        DaToolContextHolder.clear();
    }

    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    // 压缩关态不得残留上下文取回工具引用。

    @Test
    void compressionDisabled_reloadIsNotRegistered() {
        // native preset 关态下，上下文引擎的 reload 开关也必须关闭。
        var agent = HarnessFactory.createDeepAgent(
                AgentCard.builder().id("compression-agent").name("compression-agent").build(),
                DeepAgentConfig.builder().build(), null);
        try {
            agent.ensureInitialized();
            DaCompressionPromptRail.installNativePreset(agent, false);
            if (agent.getAgent().getConfig() instanceof ReActAgentConfig config) {
                assertThat(config.getContextEngineConfig().isEnableReload())
                        .as("关态 reload 开关为 false，工具不注册").isFalse();
            } else {
                fail("意外的 config 类型，测试前提失效: "
                        + agent.getAgent().getConfig().getClass());
            }
        } finally {
            agent.destroy();
        }
    }

    // 工作区会话段开关关闭时保持基础根不变。

    @Test
    void sessionSegmentDisabled_effectiveRootEqualsBase() {
        Path on = DaSessionWorkspace.effectiveRoot(baseRoot, true);
        Path off = DaSessionWorkspace.effectiveRoot(baseRoot, false);
        Path base = baseRoot.toAbsolutePath().normalize();

        assertThat(off).as("关态 effectiveRoot＝基础根（逐字节）").isEqualTo(base);
        assertThat(on).as("开态 effectiveRoot≠基础根（挂会话段）").isNotEqualTo(base);
        assertThat(on.getParent()).isEqualTo(base);
        assertThat(on.getFileName().toString()).isEqualTo("session-test");
    }

    // 结构化输出必须完整执行校验，违例数据不得放行。

    @Test
    void enumViolation_returnsValidationError() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "enum", List.of("red", "green")),
                "data", "blue"), Map.of()));

        assertThat(result.isSuccess()).as("enum 违例不放行").isFalse();
        assertThat(result.getError()).contains("not in enum").contains("blue");
    }

    @Test
    void patternViolation_returnsValidationError() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "string", "pattern", "^[A-Z]{3}-\\d{4}$"),
                "data", "invalid-format"), Map.of()));

        assertThat(result.isSuccess()).as("pattern 违例不放行").isFalse();
        assertThat(result.getError()).contains("does not match pattern");
    }

    @Test
    void numericBounds_violationsReturnValidationErrors() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput minViolation = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "integer", "minimum", 18),
                "data", 15), Map.of()));
        assertThat(minViolation.isSuccess()).as("minimum 违例不放行").isFalse();
        assertThat(minViolation.getError()).contains("< minimum");

        ToolOutput maxViolation = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "number", "maximum", 100.0),
                "data", 150.5), Map.of()));
        assertThat(maxViolation.isSuccess()).as("maximum 违例不放行").isFalse();
        assertThat(maxViolation.getError()).contains("> maximum");
    }

    @Test
    void nestedViolation_reportsPropertyPath() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object",
                        "properties", Map.of(
                                "name", Map.of("type", "string", "minLength", 2),
                                "age", Map.of("type", "integer", "minimum", 0)),
                        "required", List.of("name", "age")),
                "data", Map.of("name", "valid-name", "age", -1)), Map.of()));

        assertThat(result.isSuccess()).as("嵌套违例不放行").isFalse();
        assertThat(result.getError()).contains("/age").contains("< minimum");
    }

    @Test
    void validData_returnsStructuredResult() {
        DaStructuredOutputTool tool = new DaStructuredOutputTool();

        ToolOutput result = asToolOutput(tool.invoke(Map.of(
                "schema", Map.of("type", "object",
                        "properties", Map.of(
                                "name", Map.of("type", "string", "minLength", 2),
                                "score", Map.of("type", "number", "minimum", 0, "maximum", 100)),
                        "required", List.of("name")),
                "data", Map.of("name", "valid", "score", 85.5)), Map.of()));

        assertThat(result.isSuccess()).as("合法数据仍通过").isTrue();
        if (result.getData() instanceof Map<?, ?> data) {
            assertThat(data.get("structured")).isEqualTo(true);
        } else {
            fail("expected map data but was: " + result.getData().getClass());
        }
    }

    // 编排工具默认上架，显式关闭时仍由装配路径停止挂载。

    @Test
    void workflowTools_defaultToEnabled() {
        var properties = new DaProperties();
        assertThat(properties.getWorkflow().isEnabled())
                .as("workflow.enabled 默认 true，六件编排工具默认上架").isTrue();
    }
}
