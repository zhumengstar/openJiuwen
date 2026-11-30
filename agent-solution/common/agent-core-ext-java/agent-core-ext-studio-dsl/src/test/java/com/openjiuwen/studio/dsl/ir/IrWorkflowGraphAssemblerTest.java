/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IrWorkflowGraphAssembler 测试（FEAT-031 §7）：从 WorkflowContext 携带的 raw IR 装配工作流图；
 * 模型映射未解析或 IR 为空时装配失败，不合成空图。
 *
 * @since 0.1.2
 */
class IrWorkflowGraphAssemblerTest {
    private static final String WORKFLOW_ID = "wf-llm";

    private static Map<String, Object> llmFlowIr() {
        return Map.of(
                "workflowId", WORKFLOW_ID,
                "schemaVersion", "0.6.0",
                "workflowVersion", "0.6.0",
                "components", List.of(
                        Map.of("id", "start", "type", "jiuwen.start", "configs", Map.of()),
                        Map.of("id", "llm", "type", "jiuwen.LLMComponent",
                                "configs", Map.of("model", Map.of("modelName", "glm-4"))),
                        Map.of("id", "end", "type", "jiuwen.end",
                                "configs", Map.of("responseTemplate", "{{result}}"))),
                "connections", List.of(
                        Map.of("source", Map.of("componentId", "start"),
                                "target", Map.of("componentId", "llm")),
                        Map.of("source", Map.of("componentId", "llm"),
                                "target", Map.of("componentId", "end"))));
    }

    private static WorkflowContext contextWithIr() {
        // 13 参构造：位置 6 = workflowIr（raw IR map），位置 7 = workflowParameters
        return new WorkflowContext(WORKFLOW_ID, "wf-llm", "desc", WorkflowStatus.RUNNING,
                null, llmFlowIr(), null, ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, WORKFLOW_ID, null, null);
    }

    @Test
    void assemblesWorkflowFromContextIr() {
        IrModelMapping mapping = IrModelMapping.filledPlaceholders(Set.of("glm-4"), "http://stub/v1", "k");

        Workflow workflow = new IrWorkflowGraphAssembler(mapping).assemble(contextWithIr());

        assertThat(workflow).isNotNull();
    }

    @Test
    void unresolvedModelMappingFailsAtAssembly() {
        assertThatThrownBy(() -> new IrWorkflowGraphAssembler(IrModelMapping.empty()).assemble(contextWithIr()))
                .isInstanceOf(IrAssembleException.class);
    }

    /**
     * 空 IR（未知 workflowId，workflowIr 为空）由 §4 校验直接拒绝，装配器不合成空图：
     * 空 answer 兜底由执行器空 answer 路径承担（spec §7 实测行为，见
     * {@link IrWorkflowGraphAssembler#assemble} javadoc）。
     */
    @Test
    void nullIrFailsAtAssembly() {
        WorkflowContext ctx = new WorkflowContext("wf-unknown", "wf-unknown", "d", WorkflowStatus.RUNNING,
                null, null, null, ActionAfterCompletionType.CONTINUE, null,
                WorkflowType.GENERAL, "wf-unknown", null, null);

        assertThatThrownBy(() -> new IrWorkflowGraphAssembler(IrModelMapping.empty()).assemble(ctx))
                .isInstanceOf(IrAssembleException.class);
    }
}
