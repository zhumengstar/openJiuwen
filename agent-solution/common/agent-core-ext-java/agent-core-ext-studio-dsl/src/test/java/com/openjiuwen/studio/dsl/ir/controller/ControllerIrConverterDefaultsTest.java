/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.openjiuwen.studio.dsl.ir.IrAssembleException;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 控制器 IR 转换缺省语义测试（FEAT-031 §7）：Workflow 挂载委托 §4 SDK 校验（schema + 模型映射
 * 强校验，不构建 Workflow 图），插件 / MCP 注册项结构校验内联于 mapper。
 *
 * @since 0.1.2
 */
class ControllerIrConverterDefaultsTest {
    /**
     * 最小合法 Workflow IR；形状对齐 §4 ir_fixtures/test_llm_flow_ir.json（components/connections 必要字段）。
     *
     * @return 最小合法 Workflow IR
     */
    private static Map<String, Object> minimalWorkflowIr() {
        return Map.of(
                "workflowId", "wf1",
                "schemaVersion", "0.6.0",
                "workflowVersion", "0.6.0",
                "components", List.of(
                        Map.of("id", "start", "type", "jiuwen.start", "configs", Map.of()),
                        Map.of("id", "end", "type", "jiuwen.end", "configs", Map.of())
                ),
                "connections", List.of(
                        Map.of("source", Map.of("componentId", "start"), "target", Map.of("componentId", "end"))
                )
        );
    }

    private static Map<String, Object> workflowIrWithModel() {
        return Map.of(
                "workflowId", "wf-model",
                "schemaVersion", "0.6.0",
                "workflowVersion", "0.6.0",
                "components", List.of(
                        Map.of("id", "start", "type", "jiuwen.start", "configs", Map.of()),
                        Map.of("id", "llm", "type", "jiuwen.LLMComponent",
                                "configs", Map.of("model", Map.of("modelName", "glm-4"))),
                        Map.of("id", "end", "type", "jiuwen.end", "configs", Map.of())
                ),
                "connections", List.of(
                        Map.of("source", Map.of("componentId", "start"), "target", Map.of("componentId", "llm")),
                        Map.of("source", Map.of("componentId", "llm"), "target", Map.of("componentId", "end"))
                )
        );
    }

    // —— Workflow 挂载校验：挂载前委托 §4 StudioIrSdk.validateIr（schema + 模型映射强校验，不构建 Workflow 图） ——

    private static Map<String, Object> agentWithWorkflow() {
        // M-6：maxIteration / sysPromptTemplate 为 oracle 必填项（types.py:197-220）
        return Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "agent-1",
                "configs", Map.of("maxIteration", 20, "sysPromptTemplate", "",
                        "workflows", List.of(
                                Map.of("id", "wf-main", "name", "主", "ir_path", "ir/main.json"))));
    }

    private static AgentConfig mapAgentWithWorkflow(Map<String, Map<String, Object>> irByPath) {
        return mapAgentWithWorkflow(irByPath, null);
    }

    private static AgentConfig mapAgentWithWorkflow(Map<String, Map<String, Object>> irByPath,
                                                    IrModelMapping modelMapping) {
        ControllerIrAssembleContext.Builder b = ControllerIrAssembleContext.builder()
                .irSource(new ControllerIrSource.MapControllerIrSource(irByPath));
        if (modelMapping != null) {
            b.modelMapping(modelMapping);
        }
        return new ControllerAgentConfigMapper().map(agentWithWorkflow(), ControllerAgentOverrides.none(), b.build());
    }

    @Test
    void workflowMountValidatesThroughSdk() {
        assertThatCode(() -> mapAgentWithWorkflow(Map.of("ir/main.json", minimalWorkflowIr())))
                .doesNotThrowAnyException();
    }

    @Test
    void workflowMountRejectsInvalidWorkflow() {
        Map<String, Object> ir = new HashMap<>(minimalWorkflowIr());
        ir.remove("components");
        ControllerIrAssembleException ex = catchThrowableOfType(() ->
                        mapAgentWithWorkflow(Map.of("ir/main.json", ir)),
                ControllerIrAssembleException.class);
        assertThat(ex.code()).isEqualTo(ControllerIrAssembleException.CONTROLLER_WORKFLOW_ASSEMBLE_FAILED);
        assertThat(ex.getMessage()).contains("ir/main.json");
    }

    @Test
    void workflowMountRequiresModelMapping() {
        ControllerIrAssembleException ex = catchThrowableOfType(() ->
                        mapAgentWithWorkflow(Map.of("ir/main.json", workflowIrWithModel())),
                ControllerIrAssembleException.class);
        assertThat(ex.code()).isEqualTo(ControllerIrAssembleException.CONTROLLER_WORKFLOW_ASSEMBLE_FAILED);
        assertThat(ex.getCause()).isInstanceOf(IrAssembleException.class);
    }

    @Test
    void workflowMountWithMappingAcceptsModelWorkflow() {
        IrModelMapping mapping = new IrModelMapping(Map.of("glm-4",
                new IrModelMapping.Entry("glm-4", "https://example.com", "k", "openai")));
        assertThatCode(() -> mapAgentWithWorkflow(Map.of("ir/main.json", workflowIrWithModel()), mapping))
                .doesNotThrowAnyException();
    }

    // —— 插件 / MCP 注册项：结构校验已内联于 mapper（原 ControllerPlugin/McpConverter.defaults 语义） ——

    private static AgentConfig mapAgent(Map<String, Object> agentIr) {
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();
        return new ControllerAgentConfigMapper().map(agentIr, ControllerAgentOverrides.none(), ctx);
    }

    @Test
    void mapperKeepsNamedPluginsAndMcps() {
        Map<String, Object> plugin = Map.of("id", "p1", "name", "weather");
        Map<String, Object> mcp = Map.of("id", "m1", "name", "search");
        Map<String, Object> ir = Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "agent-1",
                "configs", Map.of("maxIteration", 20, "sysPromptTemplate", "",
                        "plugins", List.of(plugin), "mcps", List.of(mcp)));
        AgentConfig agent = mapAgent(ir);
        assertThat(agent.getAgentRuntimeConfig().plugins()).containsExactly(plugin);
        assertThat(agent.getAgentRuntimeConfig().mcps()).containsExactly(mcp);
    }

    @Test
    void mapperRejectsPluginWithoutNameOrId() {
        // M-9 起「有 id 无 name」走 name←id 兜底不再失败；失败边界收窄为 name/id 双缺
        Map<String, Object> ir = Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "agent-1",
                "configs", Map.of("maxIteration", 20, "sysPromptTemplate", "",
                        "plugins", List.of(Map.of("url", "http://x"))));
        assertThatThrownBy(() -> mapAgent(ir))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo(
                                ControllerIrAssembleException.CONTROLLER_PLUGIN_ASSEMBLE_FAILED));
    }

    @Test
    void mapperRejectsMcpWithoutNameOrId() {
        // M-9 起「有 id 无 name」走 name←id 兜底不再失败；失败边界收窄为 name/id 双缺
        Map<String, Object> ir = Map.of(
                "schemaVersion", "0.6.0",
                "agentId", "agent-1",
                "configs", Map.of("maxIteration", 20, "sysPromptTemplate", "",
                        "mcps", List.of(Map.of("url", "http://x"))));
        assertThatThrownBy(() -> mapAgent(ir))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo(
                                ControllerIrAssembleException.CONTROLLER_MCP_ASSEMBLE_FAILED));
    }
}
