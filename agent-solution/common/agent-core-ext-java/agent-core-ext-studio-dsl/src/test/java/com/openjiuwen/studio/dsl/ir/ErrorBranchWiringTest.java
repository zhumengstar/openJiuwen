/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.WorkflowSpec;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionRecovery;
import com.openjiuwen.studio.dsl.model.NodePayload;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * H1 parity: IR {@code @@} error-branch edges assemble into {@code {src}_error_branch}
 * (Python {@code error_branch_groups}).
 *
 * @since 0.1.3
 */
class ErrorBranchWiringTest {
    private static final String SRC = "node_tool";
    private static final String SUCCESS_BID = "node_tool@@exception_0";
    private static final String ERROR_BID = "node_tool@@exception_1";

    @Test
    void resolveAtAtCondition_errorLaneEqualsOne() {
        assertThat(ErrorBranchWiring.resolveAtAtCondition(ERROR_BID))
                .isEqualTo("${node_tool.result} == '1'");
    }

    @Test
    void resolveAtAtCondition_successLaneNotEqualsOne() {
        assertThat(ErrorBranchWiring.resolveAtAtCondition(SUCCESS_BID))
                .isEqualTo("${node_tool.result} != '1'");
    }

    @Test
    void isErrorLane_onlyIndexOne() {
        assertThat(ErrorBranchWiring.isErrorLane(ERROR_BID)).isTrue();
        assertThat(ErrorBranchWiring.isErrorLane(SUCCESS_BID)).isFalse();
        assertThat(ErrorBranchWiring.registrationSortKey(SUCCESS_BID))
                .isLessThan(ErrorBranchWiring.registrationSortKey(ERROR_BID));
    }

    @Test
    void wire_registersSyntheticBranchWithPassthroughSchema() {
        Workflow flow = new Workflow(new WorkflowCard("wf-err-branch", "err-branch"));
        Map<String, WorkflowComponent> byId = new LinkedHashMap<>();
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        byId.put("start", new Start());
        WorkflowComponent src = resultEmitter("ok");
        flow.addWorkflowComp(SRC, src, Map.of(), null);
        byId.put(SRC, src);
        AtomicBoolean successRan = new AtomicBoolean(false);
        AtomicBoolean errorRan = new AtomicBoolean(false);
        flow.addWorkflowComp("ok_node", marker(successRan), null, null);
        byId.put("ok_node", marker(successRan));
        flow.addWorkflowComp("err_node", marker(errorRan), null, null);
        byId.put("err_node", marker(errorRan));
        flow.setEndComp("end", marker(new AtomicBoolean()), Map.of(), null);
        byId.put("end", marker(new AtomicBoolean()));

        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(conn("start", SRC, null));
        connections.add(conn(SRC, "ok_node", SUCCESS_BID));
        connections.add(conn(SRC, "err_node", ERROR_BID));
        connections.add(conn("ok_node", "end", null));
        connections.add(conn("err_node", "end", null));

        ErrorBranchWiring.wire(flow, connections, byId);

        assertThat(byId).containsKey(SRC + "_error_branch");
        Object schema = inputsSchema(flow, SRC + "_error_branch");
        assertThat(schema).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) schema;
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) inputs.get("userFields");
        assertThat(uf).containsEntry("passthrough", "${" + SRC + "}");
    }

    @Test
    void invoke_resultOneTakesErrorLane() {
        AtomicBoolean successRan = new AtomicBoolean(false);
        AtomicBoolean errorRan = new AtomicBoolean(false);
        WorkflowOutput out = invokeWithResult(ExceptionRecovery.RESULT_FAILED, successRan, errorRan);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(errorRan.get()).as("error lane (result==1)").isTrue();
        assertThat(successRan.get()).as("success lane must not run").isFalse();
    }

    @Test
    void invoke_resultZeroTakesSuccessLane() {
        AtomicBoolean successRan = new AtomicBoolean(false);
        AtomicBoolean errorRan = new AtomicBoolean(false);
        WorkflowOutput out = invokeWithResult("0", successRan, errorRan);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(successRan.get()).as("success lane (result!=1)").isTrue();
        assertThat(errorRan.get()).as("error lane must not run").isFalse();
    }

    @Test
    void studioIrAssemble_materializesErrorBranchNode() {
        Workflow flow =
                StudioIrSdk.loadWorkflow(
                        errorBranchIr(),
                        IrAssembleContext.builder().workflowId("wf-h1-err").build());
        Object schema = inputsSchema(flow, "node_code_error_branch");
        assertThat(schema).as("synthetic error_branch registered").isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) schema;
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) inputs.get("userFields");
        assertThat(uf).containsEntry("passthrough", "${node_code}");
    }

    private static WorkflowOutput invokeWithResult(
            String result, AtomicBoolean successRan, AtomicBoolean errorRan) {
        Workflow flow = new Workflow(new WorkflowCard("wf-err-invoke", "err-invoke"));
        Map<String, WorkflowComponent> byId = new LinkedHashMap<>();
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        byId.put("start", new Start());

        WorkflowComponent src = resultEmitter(result);
        flow.addWorkflowComp(SRC, src, Map.of(), null);
        byId.put(SRC, src);
        flow.addWorkflowComp("ok_node", marker(successRan), null, null);
        byId.put("ok_node", marker(successRan));
        flow.addWorkflowComp("err_node", marker(errorRan), null, null);
        byId.put("err_node", marker(errorRan));
        flow.setEndComp("end", marker(new AtomicBoolean()), Map.of(), null);
        byId.put("end", marker(new AtomicBoolean()));

        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(conn(SRC, "ok_node", SUCCESS_BID));
        connections.add(conn(SRC, "err_node", ERROR_BID));
        ErrorBranchWiring.wire(flow, connections, byId);

        flow.addConnection("start", SRC);
        flow.addConnection("ok_node", "end");
        flow.addConnection("err_node", "end");

        WorkflowSession session =
                new WorkflowSession("wf-err-invoke", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "hello"), session, null);
    }

    private static WorkflowComponent resultEmitter(String result) {
        return new AbstractStudioNode(SRC, "test.result") {
            @Override
            protected NodePayload doInvoke(
                    Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
                return NodePayload.ofFields(Map.of(ExceptionRecovery.RESULT_KEY, result));
            }
        };
    }

    private static WorkflowComponent marker(AtomicBoolean ran) {
        return new AbstractStudioNode("marker", "test.marker") {
            @Override
            protected NodePayload doInvoke(
                    Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
                ran.set(true);
                return NodePayload.ofFields(Map.of("ok", true));
            }
        };
    }

    private static Map<String, Object> conn(String src, String tgt, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", src);
        if (branchId != null) {
            source.put("branchId", branchId);
        }
        return Map.of("source", source, "target", Map.of("componentId", tgt));
    }

    private static Object inputsSchema(Workflow flow, String compId) {
        try {
            Field internalField = Workflow.class.getDeclaredField("internal");
            internalField.setAccessible(true);
            Object internal = internalField.get(flow);
            if (!(internal instanceof BaseWorkflow base)) {
                throw new IllegalStateException("expected BaseWorkflow internal");
            }
            WorkflowSpec spec = base.getConfig().getSpec();
            NodeSpec cfg = spec.getCompConfigs().get(compId);
            assertThat(cfg).as(compId + " config").isNotNull();
            com.openjiuwen.core.workflow.CompIOConfig io = cfg.getIoConfigs();
            assertThat(io).as(compId + " io").isNotNull();
            return io.getInputsSchema().getSchema();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> errorBranchIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-h1-err");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(startNode());
        components.add(codeNode());
        components.add(messageNode("node_ok", "success-path"));
        components.add(messageNode("node_err", "error-path"));
        components.add(endNode());
        ir.put("components", components);
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(conn("node_start", "node_code", null));
        connections.add(conn("node_code", "node_ok", "node_code@@exception_0"));
        connections.add(conn("node_code", "node_err", "node_code@@exception_1"));
        connections.add(conn("node_ok", "node_end", null));
        connections.add(conn("node_err", "node_end", null));
        ir.put("connections", connections);
        return ir;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put("configs", Map.of("userFields", Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of()));
        n.put("outputs", Map.of("userFields", Map.of(), "systemFields", Map.of("query", "")));
        return n;
    }

    private static Map<String, Object> codeNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_code");
        n.put("type", "jiuwen.code");
        n.put(
                "configs",
                Map.of(
                        "code",
                        "def main(args):\n    return {'result': '0'}",
                        "language",
                        "python",
                        "exceptionProcess",
                        Map.of("handleType", "errorBranch")));
        n.put("inputs", Map.of("userFields", Map.of()));
        n.put("outputs", Map.of("userFields", Map.of("result", "")));
        return n;
    }

    private static Map<String, Object> messageNode(String id, String text) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", "jiuwen.message");
        n.put(
                "configs",
                Map.of(
                        "message",
                        Map.of("conf", Map.of("template", text)),
                        "template",
                        text));
        n.put("inputs", Map.of("userFields", Map.of()));
        n.put("outputs", Map.of("userFields", Map.of("rawOutput", "")));
        return n;
    }

    private static Map<String, Object> endNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put("configs", Map.of("responseTemplate", "{{result}}"));
        n.put("inputs", Map.of("userFields", Map.of()));
        n.put("outputs", Map.of("userFields", Map.of()));
        return n;
    }
}
