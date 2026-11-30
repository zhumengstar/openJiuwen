/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.nodes.FlowCodeNode;
import com.openjiuwen.studio.dsl.nodes.FlowKnowledgeRetrievalNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;
import com.openjiuwen.studio.dsl.python.PythonExecRequest;
import com.openjiuwen.studio.dsl.python.SubprocessPythonCodeExecutor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Guardrails / L2 regressions: no fake success, variable scope, Python isolation keys.
 *
 * @since 2026-08-17
 */

class NodeGuardrailsTest {
    @Test
    void llm_withoutWiringOrMock_failsNotFakeSuccess() {
        ComponentExecutable exec = new FlowLlmNode("llm1", Map.of("prompt", "hi"),
                NodeBuildContext.defaults("wf").testOverrides() != null
                        ? NodeBuildContext.defaults("wf").testOverrides().llmBridge()
                        : null);
        assertThatThrownBy(() -> exec.invoke(
                Map.of("userFields", Map.of()), mock(NodeSessionApi.class), mock(ModelContext.class)))
                .isInstanceOf(NodeExecutionException.class)
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.causeCode() : null)
                .isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
    }

    @Test
    void knowledge_withoutWiringOrMock_failsNotEmptyDocs() {
        ComponentExecutable exec = new FlowKnowledgeRetrievalNode("k1", Map.of());
        assertThatThrownBy(() -> exec.invoke(
                Map.of("userFields", Map.of()), mock(NodeSessionApi.class), mock(ModelContext.class)))
                .isInstanceOf(NodeExecutionException.class)
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.causeCode() : null)
                .isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
    }

    @Test
    void code_rejectsNonJavaPythonLanguage() {
        ComponentExecutable exec = new FlowCodeNode("c1", Map.of("language", "javascript", "code", "1"),
                NodeBuildContext.defaults("wf").properties(), NodeBuildContext.defaults("wf").pythonExecutor(),
                NodeBuildContext.defaults("wf").tenantId(), NodeBuildContext.defaults("wf").workflowId());
        assertThatThrownBy(() -> exec.invoke(
                Map.of("userFields", Map.of()), mock(NodeSessionApi.class), mock(ModelContext.class)))
                .isInstanceOf(NodeExecutionException.class)
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.causeCode() : null)
                .isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
    }

    @Test
    void variableScope_visibleInWorkflow_closedAfterEnd() {
        NodeBuildContext ctx = NodeBuildContext.defaults("wf-vars");
        WorkflowVariableScope scope = ctx.variableScope();
        ComponentExecutable exec = FlowSetVariableNode.fromConfigs("v1", Map.of("variableMapping", Map.of("k", "v")),
                ctx.variableScope(), ctx.workflowId());
        exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), mock(ModelContext.class));
        assertThat(scope.snapshot()).containsEntry("k", "v");

        WorkflowVariableScope child = ctx.childDepth().variableScope();
        assertThat(child.snapshot()).isEmpty();
        assertThat(scope.snapshot()).containsEntry("k", "v");

        scope.close();
        assertThatThrownBy(scope::snapshot).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void pythonIsolationDir_partitionsByTenantWorkflowNode(@TempDir Path tmp) throws Exception {
        Path dir = SubprocessPythonCodeExecutor.createIsolationWorkDir(new PythonExecRequest(
                "node-a",
                "def main(args):\n  return {}\n",
                Map.of(),
                1000L,
                "python3",
                "tenant-1",
                "wf-exec-9",
                tmp.toString(),
                false,
                java.util.List.of("PATH", "LANG")));
        assertThat(dir.toString()).contains("tenant-1");
        assertThat(dir.toString()).contains("wf-exec-9");
        assertThat(dir.toString()).contains("node-a");
        assertThat(Files.exists(dir)).isTrue();

        Path otherTenant = SubprocessPythonCodeExecutor.createIsolationWorkDir(new PythonExecRequest(
                "node-a",
                "def main(args):\n  return {}\n",
                Map.of(),
                1000L,
                "python3",
                "tenant-2",
                "wf-exec-9",
                tmp.toString(),
                false,
                java.util.List.of("PATH")));
        assertThat(otherTenant.getParent().getParent().getParent().getFileName().toString())
                .isEqualTo("tenant-2");
        assertThat(dir.getParent().getParent().getParent().getFileName().toString()).isEqualTo("tenant-1");
    }

    @Test
    void code_rejectsJavaLanguage() {
        ComponentExecutable exec = new FlowCodeNode("c1", Map.of("language", "java", "code", "x = 1"),
                NodeBuildContext.defaults("wf").properties(), NodeBuildContext.defaults("wf").pythonExecutor(),
                NodeBuildContext.defaults("wf").tenantId(), NodeBuildContext.defaults("wf").workflowId());
        assertThatThrownBy(() -> exec.invoke(
                Map.of("userFields", Map.of()), mock(NodeSessionApi.class), mock(ModelContext.class)))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("unsupported language=java");
    }
}
