/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.WorkflowSpec;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.studio.dsl.testsupport.LogbackCapture;
import com.openjiuwen.studio.dsl.util.ConditionEvaluator;
import com.openjiuwen.studio.dsl.util.PathResolver;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * SIT corpus + ISSUE §7.2 exact regression: entry {@code loginFlag} drives {@code jiuwen.branch}.
 *
 * <p>Fixture: {@code /ir_fixtures/test_branch_entry_field_ir.json} (Studio-export shape; branch
 * declares empty inputs — assembler must inject condition refs).
 *
 * @since 0.1.2
 */
class BranchEntryFieldSitCorpusTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FIXTURE = "/ir_fixtures/test_branch_entry_field_ir.json";
    private static final String COND = "(${node_start.userFields.loginFlag} != '1')";

    @Test
    void sitCorpus_assembleInjectsLoginFlagRef() throws Exception {
        Workflow flow = loadFixtureWorkflow();
        Object schema = branchInputsSchema(flow);
        assertThat(schema).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) ((Map<?, ?>) schema).get("userFields");
        assertThat(uf).containsEntry("loginFlag", "${node_start.userFields.loginFlag}");
        assertThat(PathResolver.get(uf, "node_start.userFields.loginFlag"))
                .contains("${node_start.userFields.loginFlag}");
    }

    @Test
    void exactRegression_loginFlagOneSelectsDefaultNotIf() throws Exception {
        // ISSUE §7.2: loginFlag=1 → if=false → default; must not run node_qa.
        assertThat(ConditionEvaluator.matches(COND, Map.of("loginFlag", "1"))).isFalse();

        try (LogbackCapture graphLog = LogbackCapture.start("com.openjiuwen.core.graph.Vertex")) {
            WorkflowOutput out = invokeFixture("1");
            assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
            List<String> msgs = graphLog.lines();
            assertThat(msgs)
                    .as("default edge target node_pass must run")
                    .anyMatch(m -> m.contains("batch-in node [node_pass]"));
            assertThat(msgs)
                    .as("if edge target node_qa must NOT run")
                    .noneMatch(m -> m.contains("batch-in node [node_qa]"));
        }
    }

    @Test
    void exactRegression_loginFlagZeroSelectsIfNotDefault() throws Exception {
        assertThat(ConditionEvaluator.matches(COND, Map.of("loginFlag", "0"))).isTrue();

        try (LogbackCapture graphLog = LogbackCapture.start("com.openjiuwen.core.graph.Vertex")) {
            WorkflowOutput out = invokeFixture("0");
            assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
            List<String> msgs = graphLog.lines();
            assertThat(msgs)
                    .as("if edge target node_qa must run")
                    .anyMatch(m -> m.contains("batch-in node [node_qa]"));
            assertThat(msgs)
                    .as("default edge target node_pass must NOT run")
                    .noneMatch(m -> m.contains("batch-in node [node_pass]"));
        }
    }

    @Test
    void unresolvedConditionRefThrowsAndWarns() {
        try (LogbackCapture capture = LogbackCapture.start(ConditionEvaluator.class)) {
            assertThatThrownBy(() -> ConditionEvaluator.matches(COND, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("field ref unresolved")
                    .hasMessageContaining("loginFlag");
            assertThat(capture.lines())
                    .anyMatch(m -> m.contains("field ref unresolved") && m.contains("loginFlag"));
        }
    }

    private static WorkflowOutput invokeFixture(String loginFlag) throws Exception {
        Workflow flow = loadFixtureWorkflow();
        WorkflowSession session =
                new WorkflowSession("wf-branch-entry-field", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "hello", "loginFlag", loginFlag), session, null);
    }

    @SuppressWarnings("unchecked")
    private static Workflow loadFixtureWorkflow() throws Exception {
        try (InputStream in = BranchEntryFieldSitCorpusTest.class.getResourceAsStream(FIXTURE)) {
            assertThat(in).as(FIXTURE).isNotNull();
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> ir = MAPPER.readValue(json, Map.class);
            return StudioIrSdk.loadWorkflow(
                    ir, IrAssembleContext.builder().workflowId("wf-branch-entry-field").build());
        }
    }

    private static Object branchInputsSchema(Workflow flow) throws ReflectiveOperationException {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object internal = internalField.get(flow);
        if (!(internal instanceof BaseWorkflow base)) {
            throw new IllegalStateException("expected BaseWorkflow internal");
        }
        WorkflowSpec spec = base.getConfig().getSpec();
        NodeSpec cfg = spec.getCompConfigs().get("node_branch");
        assertThat(cfg).as("node_branch").isNotNull();
        com.openjiuwen.core.workflow.CompIOConfig io = cfg.getIoConfigs();
        assertThat(io).isNotNull();
        return io.getInputsSchema().getSchema();
    }
}
