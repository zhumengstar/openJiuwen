/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.common.exception.ExecutionError;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.studio.dsl.adapter.control.StudioSubWorkflowAssembler;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionProcessConfig;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionRecovery;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowapi.FlowApiErrors;
import com.openjiuwen.studio.dsl.flowapi.FlowApiStatusCode;
import com.openjiuwen.studio.dsl.flowsubworkflow.SubWorkflowException;
import com.openjiuwen.studio.dsl.flowstreamtransform.FlowStreamTransformEngine;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrComponentFactory;
import com.openjiuwen.studio.dsl.ir.IrNodeDeclarations;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.nodes.FlowCodeNode;
import com.openjiuwen.studio.dsl.nodes.FlowExceptionNode;
import com.openjiuwen.studio.dsl.nodes.FlowMcpNode;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.openjiuwen.studio.dsl.nodes.FlowSubWorkflowNode;
import com.openjiuwen.studio.dsl.support.InMemoryToolRegistry;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parity for Python {@code exception_handler} defaultOutputs / errorBranch recovery
 * (FEAT-031 problems 8 / 9).
 *
 * @since 2026-09-03
 */
class ExceptionDefaultOutputsRecoveryTest {
    /** Python 101162 ({@code SubWorkflowException.EXECUTION_ERROR}) — a business code. */
    private static final int SUBWORKFLOW_EXECUTION_ERROR = 101162;

    /** Python 101624 ({@code StatusCode.EXPRESSION_CONDITION_EVAL_ERROR}) — branch condition eval. */
    private static final int EXPRESSION_CONDITION_EVAL_ERROR = 101624;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> errorBodyOf(Map<String, Object> recovered) {
        return (Map<String, Object>) recovered.get("errorBody");
    }

    @Test
    void handleDefaultOutputs_mergesDefaultsAndErrorBody() {
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of(
                        "exceptionProcess",
                        Map.of(
                                "handleType", "defaultOutputs",
                                "defaultOutputs", Map.of("answer", "fallback", "nested", Map.of("x", 1)))),
                "jiuwen.code",
                // M10: the schema base is the node-level outputs declaration, not configs.outputs.
                Map.of("answer", "", "nested", Map.of("x", 0, "y", 2)));
        assertThat(cfg.isDefaultOutputs()).isTrue();

        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(
                new NodeExecutionException("n1", "jiuwen.code", NodeCauseCode.NODE_INVOKE_FAILED, "boom"),
                cfg);

        assertThat(recovered).containsEntry("answer", "fallback");
        assertThat(recovered).containsEntry("isSuccess", false);
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) recovered.get("nested");
        assertThat(nested).containsEntry("x", 1).containsEntry("y", 2);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) recovered.get("errorBody");
        assertThat(body.get("errorMessage").toString()).contains("boom");
        assertThat(body).containsEntry("errorCode", -1);
    }

    @Test
    void defaultOutputs_schemaBaseComesFromNodeLevelOutputs() {
        // Python _parse_exception_config: outputs_schema = _convert_schema(node.get("outputs")) —
        // undeclared defaultOutputs fields still recover with their declared empty form.
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("a", "fallback"))),
                "jiuwen.code",
                Map.of("a", "", "b", ""));

        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(
                new NodeExecutionException("n1", "jiuwen.code", NodeCauseCode.NODE_INVOKE_FAILED, "boom"), cfg);

        assertThat(recovered).containsEntry("a", "fallback").containsEntry("b", "");
    }

    @Test
    void defaultOutputs_withoutNodeLevelOutputs_keepsOnlyDefaults() {
        // configs.outputs is never the schema base in the oracle — the assembler passes node.get("outputs").
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("a", "fallback")),
                        "outputs",
                        Map.of("a", "", "b", "")),
                "jiuwen.code");

        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(
                new NodeExecutionException("n1", "jiuwen.code", NodeCauseCode.NODE_INVOKE_FAILED, "boom"), cfg);

        assertThat(recovered).containsEntry("a", "fallback").doesNotContainKey("b");
    }

    @Test
    void mcpNode_keepsRecoverySchemaBaseEmpty() {
        // Python: node_type in ("jiuwen.mcp", "jiuwen.flowMcp") → outputs_schema = {} (type descriptors
        // such as {"type": "array"} must not leak into the recovery payload).
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered"))),
                "jiuwen.mcp",
                Map.of("type", "array"));

        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(
                new NodeExecutionException("mcp1", "jiuwen.mcp", NodeCauseCode.NODE_INVOKE_FAILED, "boom"), cfg);

        assertThat(recovered).containsEntry("result", "recovered").doesNotContainKey("type");
    }

    @Test
    void flowMcpAliasNodeType_keepsRecoverySchemaBaseEmpty() {
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered"))),
                "jiuwen.flowMcp",
                Map.of("type", "array"));

        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(
                new NodeExecutionException("mcp2", "jiuwen.mcp", NodeCauseCode.NODE_INVOKE_FAILED, "boom"), cfg);

        assertThat(recovered).containsEntry("result", "recovered").doesNotContainKey("type");
    }

    @Test
    void assembledMcpNode_keepsSchemaBaseEmptyForBothIrTypeSpellings() {
        // Both IR spellings assemble to FlowMcpNode, whose canonical nodeType ("jiuwen.mcp") is the
        // key ExceptionProcessConfig.parse sees — the MCP branch must still fire.
        for (String irType : List.of("jiuwen.mcp", "jiuwen.flowMcp")) {
            Map<String, Object> configs = Map.of(
                    "exceptionProcess",
                    Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered")));
            WorkflowComponent component = IrComponentFactory.createSimple(
                    "mcp9",
                    irType,
                    configs,
                    new IrNodeDeclarations("MCP节点", Map.of(), Map.of("type", "array")),
                    IrAssembleContext.builder().workflowId("wf").build());

            assertThat(component).isInstanceOf(FlowMcpNode.class);
            ExceptionProcessConfig bound =
                    component instanceof FlowMcpNode mcp ? mcp.exceptionProcess() : null;
            assertThat(bound.nodeType()).isEqualTo("jiuwen.mcp");
            assertThat(bound.outputsSchema()).isEmpty();
        }
    }

    @Test
    void assembledCodeNode_recoversNodeLevelOutputsFields() {
        // Assembler seam: IrComponentFactory.createSimple(id, type, configs, decl, ctx) binds the
        // node-level outputs declaration onto the component (Python node.get("outputs")).
        Map<String, Object> configs = Map.of(
                "language",
                "javascript",
                "exceptionProcess",
                Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered")));
        WorkflowComponent component = IrComponentFactory.createSimple(
                "code9",
                "jiuwen.code",
                configs,
                new IrNodeDeclarations("代码节点", Map.of(), Map.of("result", "", "extra", "")),
                IrAssembleContext.builder().workflowId("wf").build());

        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) component.invoke(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("result", "recovered").containsEntry("extra", "");
    }

    @Test
    void codeNode_defaultOutputs_recoversInsteadOfThrowing() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("language", "python");
        configs.put("code", "def main(args):\n    raise RuntimeError('x')\n");
        configs.put(
                "exceptionProcess",
                Map.of(
                        "handleType", "defaultOutputs",
                        "defaultOutputs", Map.of("result", "recovered")));

        FlowCodeNode node = FlowCodeNode.fromConfigs("code1", configs);
        assertThat(node.exceptionProcess().isDefaultOutputs()).isTrue();

        // Without a real python runner init may fail config — force invoke path via NODE_CONFIG
        // by unsupported language after binding recovery: use empty code that fails at execute.
        // Prefer: language python + missing main → PYTHON_NON_ZERO when python available;
        // always-works path: throw from unsupported language but recovery wraps NODE_CONFIG_INVALID.
        configs.put("language", "javascript");
        FlowCodeNode js = FlowCodeNode.fromConfigs("code2", configs);

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) js.invoke(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(out).containsKey("userFields");
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("result", "recovered");
        assertThat(uf).containsEntry("isSuccess", false);
    }

    @Test
    void exceptionNode_stillAbortsEvenWithDefaultOutputsConfig() {
        // jiuwen.exception is in NO_EXCEPTION_TYPES — soft config must not recover
        assertThatThrownBy(() -> FlowExceptionNode.fromConfigs(
                                "ex",
                                Map.of(
                                        "handleType",
                                        "soft",
                                        "defaultOutputs",
                                        Map.of("a", 1),
                                        "exceptionProcess",
                                        Map.of(
                                                "handleType",
                                                "defaultOutputs",
                                                "defaultOutputs",
                                                Map.of("a", 1))))
                        .invoke(
                                Map.of("userFields", Map.of("message", "x")),
                                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException.class);
    }

    @Test
    void interruptHandleType_stillPropagates() {
        Map<String, Object> configs = Map.of(
                "language",
                "javascript",
                "exceptionProcess",
                Map.of("handleType", "interrupt", "defaultOutputs", Map.of("result", "nope")));
        FlowCodeNode node = FlowCodeNode.fromConfigs("code3", configs);
        assertThatThrownBy(
                        () ->
                                node.invoke(
                                        Map.of(),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.causeCode() : null)
                .isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
    }

    @Test
    void handleErrorBranch_returnsFailedResultMarker() {
        Map<String, Object> recovered = ExceptionRecovery.handleErrorBranch(
                new NodeExecutionException("n1", "jiuwen.code", NodeCauseCode.NODE_INVOKE_FAILED, "boom"));
        assertThat(recovered)
                .containsEntry(ExceptionRecovery.RESULT_KEY, ExceptionRecovery.RESULT_FAILED)
                .containsEntry(ExceptionRecovery.CLASSIFICATION_ID_KEY, ExceptionRecovery.INVALID_CLASSIFICATION_ID)
                .containsEntry("isSuccess", false);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) recovered.get("errorBody");
        assertThat(body.get("errorMessage").toString()).contains("boom");
    }

    @Test
    void codeNode_errorBranch_recoversInsteadOfThrowing() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("language", "javascript");
        configs.put(
                "exceptionProcess",
                Map.of("handleType", "errorBranch"));

        FlowCodeNode node = FlowCodeNode.fromConfigs("code_eb", configs);
        assertThat(node.exceptionProcess().isErrorBranch()).isTrue();

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) node.invoke(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf)
                .containsEntry("result", "1")
                .containsEntry("classificationId", -1)
                .containsEntry("isSuccess", false);
    }

    @Test
    void messageNode_errorBranch_notAllowed_stillThrows() {
        // Python _NO_ERROR_BRANCH_TYPES includes jiuwen.message
        Map<String, Object> configs = Map.of(
                "exceptionProcess", Map.of("handleType", "errorBranch"));
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(configs, "jiuwen.message");
        assertThat(cfg.isErrorBranch()).isFalse();
        assertThat(ExceptionRecovery.tryErrorBranch(
                        new NodeExecutionException("m", "jiuwen.message", NodeCauseCode.NODE_INVOKE_FAILED, "x"),
                        cfg))
                .isEmpty();
    }

    @Test
    void handleDefaultOutputs_transmitsBusinessErrorCode() {
        // Python _format_inner_exception: JiuWenBaseException → (error.message, error.error_code)
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered"))),
                "jiuwen.subWorkflow");

        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(
                new NodeExecutionException(
                        "sub1",
                        "jiuwen.subWorkflow",
                        NodeCauseCode.NODE_INVOKE_FAILED,
                        "subworkflow timeout",
                        SUBWORKFLOW_EXECUTION_ERROR),
                cfg);

        assertThat(recovered).containsEntry("result", "recovered").containsEntry("isSuccess", false);
        assertThat(errorBodyOf(recovered)).containsEntry("errorCode", SUBWORKFLOW_EXECUTION_ERROR);
        assertThat(errorBodyOf(recovered).get("errorMessage").toString()).contains("subworkflow timeout");
    }

    @Test
    void handleErrorBranch_transmitsBusinessErrorCode() {
        Map<String, Object> recovered = ExceptionRecovery.handleErrorBranch(new NodeExecutionException(
                "sub1",
                "jiuwen.subWorkflow",
                NodeCauseCode.NODE_INVOKE_FAILED,
                "subworkflow timeout",
                SUBWORKFLOW_EXECUTION_ERROR));

        assertThat(recovered)
                .containsEntry(ExceptionRecovery.RESULT_KEY, ExceptionRecovery.RESULT_FAILED)
                .containsEntry("isSuccess", false);
        assertThat(errorBodyOf(recovered)).containsEntry("errorCode", SUBWORKFLOW_EXECUTION_ERROR);
    }

    @Test
    void exceptionWithoutBusinessCode_keepsMinusOne() {
        NodeExecutionException legacy =
                new NodeExecutionException("n1", "jiuwen.code", NodeCauseCode.NODE_INVOKE_FAILED, "boom");
        assertThat(legacy.errorCode()).isEqualTo(NodeExecutionException.NO_ERROR_CODE);

        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of("exceptionProcess", Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of())),
                "jiuwen.code");
        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(legacy, cfg);
        assertThat(errorBodyOf(recovered)).containsEntry("errorCode", -1);
    }

    @Test
    void nonBusinessException_fallsBackToMinusOneWithReadableMessage() {
        // Python: repr(error) with errorCode -1 for anything that is not a JiuWenBaseException
        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of("exceptionProcess", Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of())),
                "jiuwen.code");

        Map<String, Object> recovered =
                ExceptionRecovery.handleDefaultOutputs(new IllegalStateException("boom"), cfg);

        assertThat(errorBodyOf(recovered)).containsEntry("errorCode", -1);
        assertThat(errorBodyOf(recovered)).containsEntry("errorMessage", "IllegalStateException: boom");
    }

    @Test
    void flowApiFailure_transmitsStatusCodeThroughRecovery() {
        // M5 producers (FlowApiErrors) now hand their Python code to the recovery artifact.
        NodeExecutionException failure = FlowApiErrors.ofCode(
                "p1", FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.code(), "plugin flow execute inner failed");
        assertThat(failure.errorCode()).isEqualTo(FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.code());

        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of("exceptionProcess", Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of())),
                "jiuwen.plugin");
        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(failure, cfg);
        assertThat(errorBodyOf(recovered)).containsEntry("errorCode", 101745);
    }

    @Test
    void pluginNode_defaultOutputs_recoversWithRealErrorCode() {
        Map<String, Object> configs = Map.of(
                "mockResponse",
                Map.of("temp", 25),
                "exceptionProcess",
                Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered")));
        FlowPluginNode node = FlowPluginNode.fromConfigs("p", configs, new InMemoryToolRegistry());

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) node.invoke(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("result", "recovered").containsEntry("isSuccess", false);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) uf.get("errorBody");
        // Python flow_api: outputs.get("errCode", 101745) — the code must survive into recovery.
        assertThat(body).containsEntry("errorCode", 101745);
    }

    @Test
    void streamTransformFailure_transmitsErrorCodeThroughRecovery() {
        // Python FlowStreamTransformStatusCode.TRANSFORMER_CONFIG_ERROR = 101172
        NodeExecutionException failure = FlowStreamTransformEngine.buildError(
                "st1", FlowStreamTransformEngine.TRANSFORMER_CONFIG_ERROR, "transformer config error");
        assertThat(failure.errorCode()).isEqualTo(101172);

        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of("exceptionProcess", Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of())),
                "jiuwen.streamTransform");
        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(failure, cfg);
        assertThat(errorBodyOf(recovered)).containsEntry("errorCode", 101172);
    }

    @Test
    void branchConditionTypeError_transmitsBranchCodeThroughRecovery() {
        // M1×M9: a mixed-type relational compare fails the branch condition with the oracle's
        // branch-eval business code (Python _evaluate_ast → EXPRESSION_CONDITION_EVAL_ERROR),
        // not NODE_INVOKE_FAILED/-1. Route-registered shape = the IR production path.
        Map<String, Object> configs = Map.of(
                "branches",
                List.of(
                        Map.of("branchId", "if", "condition", "${s} > 5", "targets", List.of("n2")),
                        Map.of("branchId", "default", "isDefault", true)),
                "exceptionProcess",
                Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered")));
        FlowBranchNode node = FlowBranchNode.fromConfigs("branch1", configs);

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) node.invoke(
                        Map.of("userFields", Map.of("s", "abc")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("result", "recovered").containsEntry("isSuccess", false);
        assertThat(errorBodyOf(uf)).containsEntry("errorCode", EXPRESSION_CONDITION_EVAL_ERROR);
    }

    @Test
    void branchConditionTypeError_withoutRoutes_stillCarriesBranchCode() {
        // Legacy select path (no IR targets registered) — the code must survive the same way.
        FlowBranchNode node = FlowBranchNode.fromConfigs(
                "branch2",
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "if", "condition", "${s} > 5"),
                                Map.of("branchId", "default", "isDefault", true))));

        assertThatThrownBy(
                        () ->
                                node.invoke(
                                        Map.of("userFields", Map.of("s", "abc")),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.errorCode() : -1)
                .isEqualTo(EXPRESSION_CONDITION_EVAL_ERROR);
    }

    /** Child component that fails with a given execution failure. */
    private static final class FailingChild extends ComponentExecutable {
        private final ExecutionError failure;

        FailingChild(ExecutionError failure) {
            this.failure = failure;
        }

        @Override
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            throw failure;
        }
    }

    @Test
    void subWorkflowChildFailure_transmitsErrorCodeEndToEnd() {
        // Python build_sub_workflow_error: EXECUTION_ERROR = 101162 — the M9 acceptance scenario.
        Map<String, Object> body = childFailureRecovery(SubWorkflowException.executionError("child boom"));
        assertThat(body).containsEntry("errorCode", 101162);
        assertThat(body.get("errorMessage").toString()).contains("child boom");
    }

    @Test
    void subWorkflowChildNodeFailure_transmitsErrorCodeEndToEnd() {
        // Python `except JiuWenBaseException: raise` — a child *node* business failure keeps its code.
        Map<String, Object> body = childFailureRecovery(new NodeExecutionException(
                "child", "jiuwen.code", NodeCauseCode.NODE_INVOKE_FAILED, "code boom", 101745));
        assertThat(body).containsEntry("errorCode", 101745);
        assertThat(body.get("errorMessage").toString()).contains("code boom");
    }

    /**
     * Recover a failing child through the production {@code invokeViaCore} path (real session, so
     * {@code session.getInner() != null}) and return the recovery artifact's errorBody.
     *
     * @param childFailure failure thrown by the child component
     * @return errorBody of the recovered defaultOutputs artifact
     */
    private static Map<String, Object> childFailureRecovery(ExecutionError childFailure) {
        Map<String, Object> configs = Map.of(
                "workflowId",
                "child",
                "exceptionProcess",
                Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of("result", "recovered")));
        FlowSubWorkflowNode node = AssemblyTestSupport.subWorkflowNode(
                "nest",
                configs,
                List.of(new StudioSubWorkflowAssembler.OrderedChild("child", new FailingChild(childFailure))),
                NodeBuildContext.defaults("wf"));

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) node.invoke(Map.of("userFields", Map.of()), realSession("nest"), null);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("result", "recovered").containsEntry("isSuccess", false);
        return errorBodyOf(uf);
    }

    /**
     * Real session (getInner() != null) so the node takes the production invokeViaCore path.
     *
     * @param nodeId node id
     * @return real node session
     */
    private static NodeSessionApi realSession(String nodeId) {
        WorkflowSession wf = new WorkflowSession("wf", null, null, InMemoryState.create(), null);
        return new NodeSessionApi(new NodeSession(wf, nodeId));
    }
}
