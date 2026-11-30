/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.workflow.Workflow;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Smoke test for Studio IR workflow assemble from fixture.
 *
 * @since 0.1.1
 */
class IrWorkflowAssemblerTest {
    @Test
    void assemblesLlmFlowIrFixture() throws Exception {
        String json;
        try (InputStream in = getClass().getResourceAsStream("/ir_fixtures/test_llm_flow_ir.json")) {
            assertThat(in).as("classpath ir fixture").isNotNull();
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> ir = new ObjectMapper().readValue(json, Map.class);
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "test-key");
        Workflow workflow =
                StudioIrSdk.loadWorkflow(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("test_llm_id")
                                .modelMapping(mapping)
                                .build());
        assertThat(workflow).isNotNull();
        WorkflowAgent agent = StudioIrSdk.toWorkflowAgent(workflow, "test_llm_id", "desc");
        assertThat(agent).isNotNull();
    }
}
