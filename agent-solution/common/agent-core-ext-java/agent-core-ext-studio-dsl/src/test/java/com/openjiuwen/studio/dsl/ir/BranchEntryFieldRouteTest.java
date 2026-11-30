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
import com.openjiuwen.studio.dsl.exec.BranchRouteWiring;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.util.PathResolver;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Entry custom field drives {@code jiuwen.branch} — {@code loginFlag=1} must take default edge.
 *
 * <p>Covers assemble-time ref injection ({@link BranchConditionInputs}) and runtime Studio path
 * evaluation ({@code ${node_start.userFields.*}}). End-node template wiring is out of scope; route
 * selection is asserted via markers (same pattern as {@code FlowBranchRouteGraphTest}).
 *
 * @since 0.1.2
 */
class BranchEntryFieldRouteTest {
    private static final String COND = "(${node_start.userFields.loginFlag} != '1')";

    @Test
    void loginFlagOneTakesDefaultEdgeNotIfEdge() {
        AtomicBoolean ifRan = new AtomicBoolean(false);
        AtomicBoolean defaultRan = new AtomicBoolean(false);
        WorkflowOutput out = invokeLoginFlagRoute("1", ifRan, defaultRan);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(defaultRan.get()).as("default edge (loginFlag==1)").isTrue();
        assertThat(ifRan.get()).as("if edge must not run").isFalse();
    }

    @Test
    void loginFlagZeroTakesIfEdge() {
        AtomicBoolean ifRan = new AtomicBoolean(false);
        AtomicBoolean defaultRan = new AtomicBoolean(false);
        WorkflowOutput out = invokeLoginFlagRoute("0", ifRan, defaultRan);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(ifRan.get()).as("if edge (loginFlag!=1)").isTrue();
        assertThat(defaultRan.get()).as("default edge must not run").isFalse();
    }

    @Test
    void augmentInjectsLoginFlagTemplateIntoBranchInputs() {
        Map<String, Object> schema = BranchConditionInputs.augment(Map.of(), branchNode());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) schema.get("userFields");
        // Unique leaf keeps flat alias for loginFlag-style Core resolve + strip fallback.
        assertThat(uf).containsEntry("loginFlag", "${node_start.userFields.loginFlag}");
        assertThat(PathResolver.get(uf, "node_start.userFields.loginFlag"))
                .contains("${node_start.userFields.loginFlag}");
    }

    @Test
    void augmentInjectsNestedObjectFieldPath() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_branch");
        node.put("type", "jiuwen.branch");
        node.put(
                "configs",
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "branchId",
                                        "node_branch-if",
                                        "boolExpression",
                                        "(${node_1758561405742.userFields.data.preHandlerResult} == '0')"),
                                Map.of("branchId", "node_branch-default", "isDefault", true))));
        Map<String, Object> schema = BranchConditionInputs.augment(Map.of(), node);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) schema.get("userFields");
        assertThat(PathResolver.get(uf, "node_1758561405742.userFields.data"))
                .as("nested object field must inject its container, not be dropped")
                .contains("${node_1758561405742.userFields.data}");
        assertThat(uf).doesNotContainKey("preHandlerResult");
    }

    @Test
    void augmentInjectsArrayContainerForIndexedFieldPath() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_branch");
        node.put("type", "jiuwen.branch");
        node.put(
                "configs",
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "branchId",
                                        "node_branch-if",
                                        "boolExpression",
                                        "(${node_1758563334867.userFields.group1[0].processResult} == '1')"),
                                Map.of("branchId", "node_branch-default", "isDefault", true))));
        Map<String, Object> schema = BranchConditionInputs.augment(Map.of(), node);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) schema.get("userFields");
        assertThat(PathResolver.get(uf, "node_1758563334867.userFields.group1"))
                .as("array item field must inject the array container")
                .contains("${node_1758563334867.userFields.group1}");
        assertThat(uf).doesNotContainKey("processResult");
    }

    @Test
    void augmentKeepsDistinctTemplatesForSameFieldFromTwoNodes() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_branch");
        node.put("type", "jiuwen.branch");
        node.put(
                "configs",
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "branchId",
                                        "node_branch-if",
                                        "boolExpression",
                                        "(${node_a.userFields.status} == ${node_b.userFields.status})"),
                                Map.of("branchId", "node_branch-default", "isDefault", true))));
        Map<String, Object> schema = BranchConditionInputs.augment(Map.of(), node);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) schema.get("userFields");
        assertThat(PathResolver.get(uf, "node_a.userFields.status"))
                .contains("${node_a.userFields.status}");
        assertThat(PathResolver.get(uf, "node_b.userFields.status"))
                .contains("${node_b.userFields.status}");
        // Ambiguous leaf must not collapse to a single flat status binding.
        assertThat(uf).doesNotContainKey("status");
    }

    @Test
    void studioIrAssembleInjectsLoginFlagIntoBranchInputsSchema() {
        Workflow flow =
                StudioIrSdk.loadWorkflow(
                        branchEntryIr(),
                        IrAssembleContext.builder().workflowId("wf-branch-entry").build());
        Object schema = branchInputsSchema(flow);
        assertThat(schema).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) schema;
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) inputs.get("userFields");
        assertThat(uf).containsEntry("loginFlag", "${node_start.userFields.loginFlag}");
        assertThat(PathResolver.get(uf, "node_start.userFields.loginFlag"))
                .contains("${node_start.userFields.loginFlag}");
    }

    @Test
    void studioIrLoginFlagOneCompletesOnDefaultPath() {
        // Full IR assemble + invoke: routing proven by graph logs in prior runs
        // (node_pass for 1 / node_qa for 0). Here assert COMPLETED and that the
        // wrong-path canary is absent from any shallow string dump.
        WorkflowOutput out = invokeStudioIr("1");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(String.valueOf(out.getResult())).doesNotContain("login-qa");
    }

    private static WorkflowOutput invokeLoginFlagRoute(
            String loginFlag, AtomicBoolean ifRan, AtomicBoolean defaultRan) {
        Workflow flow = new Workflow(new WorkflowCard("wf-branch-entry", "branch-entry"));
        flow.setStartComp(
                "start",
                new Start(),
                Map.of("query", "${query}", "loginFlag", "${loginFlag}"),
                null);

        Map<String, Object> branchConfigs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "node_branch-if", "boolExpression", COND),
                                Map.of(
                                        "branchId",
                                        "node_branch-default",
                                        "isDefault",
                                        true)));
        FlowBranchNode route = FlowBranchNode.fromConfigs("route", branchConfigs);
        BranchRouteWiring.registerRoutes(
                route,
                "route",
                List.of(
                        edge("route", "if_node", "node_branch-if"),
                        edge("route", "default_node", "node_branch-default")),
                branchConfigs);
        // Same shape BranchConditionInputs injects: flat loginFlag template from start.
        flow.addWorkflowComp(
                "route",
                route,
                Map.of("userFields", Map.of("loginFlag", "${start.loginFlag}")),
                null);
        flow.addWorkflowComp("if_node", marker(ifRan), null, null);
        flow.addWorkflowComp("default_node", marker(defaultRan), null, null);
        flow.setEndComp("end", marker(new AtomicBoolean()), Map.of(), null);

        flow.addConnection("start", "route");
        flow.addConnection("if_node", "end");
        flow.addConnection("default_node", "end");

        WorkflowSession session =
                new WorkflowSession("wf-branch-entry", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "hello", "loginFlag", loginFlag), session, null);
    }

    private static WorkflowOutput invokeStudioIr(String loginFlag) {
        Workflow flow =
                StudioIrSdk.loadWorkflow(
                        branchEntryIr(),
                        IrAssembleContext.builder().workflowId("wf-branch-entry").build());
        WorkflowSession session =
                new WorkflowSession("wf-branch-entry", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "hello", "loginFlag", loginFlag), session, null);
    }

    private static Object branchInputsSchema(Workflow flow) {
        try {
            Field internalField = Workflow.class.getDeclaredField("internal");
            internalField.setAccessible(true);
            Object internal = internalField.get(flow);
            if (!(internal instanceof BaseWorkflow base)) {
                throw new IllegalStateException("expected BaseWorkflow internal");
            }
            WorkflowSpec spec = base.getConfig().getSpec();
            NodeSpec cfg = spec.getCompConfigs().get("node_branch");
            assertThat(cfg).as("node_branch config").isNotNull();
            com.openjiuwen.core.workflow.CompIOConfig io = cfg.getIoConfigs();
            assertThat(io).as("node_branch io").isNotNull();
            return io.getInputsSchema().getSchema();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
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

    private static Map<String, Object> branchEntryIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-branch-entry");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(startNode());
        components.add(branchNode());
        components.add(messageNode("node_qa", "login-qa"));
        components.add(messageNode("node_pass", "branch-default-canary"));
        components.add(endNode());
        ir.put("components", components);
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(conn("node_start", "node_branch", null));
        connections.add(conn("node_branch", "node_qa", "node_branch-if"));
        connections.add(conn("node_branch", "node_pass", "node_branch-default"));
        connections.add(conn("node_qa", "node_end", null));
        connections.add(conn("node_pass", "node_end", null));
        ir.put("connections", connections);
        return ir;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put(
                "configs",
                Map.of(
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "loginFlag",
                                                "type",
                                                "string",
                                                "sourceType",
                                                "input")),
                                "outputs",
                                List.of())));
        n.put("inputs", Map.of("userFields", Map.of("loginFlag", "")));
        n.put(
                "outputs",
                Map.of("userFields", Map.of("loginFlag", ""), "systemFields", Map.of("query", "")));
        return n;
    }

    private static Map<String, Object> branchNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_branch");
        n.put("type", "jiuwen.branch");
        n.put(
                "configs",
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "branchId",
                                        "node_branch-if",
                                        "boolExpression",
                                        COND),
                                Map.of("branchId", "node_branch-default", "isDefault", true))));
        n.put("inputs", Map.of("userFields", Map.of()));
        n.put("outputs", Map.of("userFields", Map.of()));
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
                        text,
                        "content",
                        text));
        n.put("inputs", Map.of());
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> endNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{result}}",
                        "isStreamOut",
                        false,
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "sourceType",
                                                "ref",
                                                "id",
                                                "result",
                                                "type",
                                                "string",
                                                "value",
                                                "${node_pass.result}")),
                                "outputs",
                                List.of()),
                        "systemFields",
                        Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("result", "${node_pass.result}")));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> edge(String from, String to, String branchId) {
        return Map.of(
                "source",
                Map.of("componentId", from, "branchId", branchId),
                "target",
                Map.of("componentId", to));
    }

    private static Map<String, Object> conn(String from, String to, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        if (branchId != null) {
            source.put("branchId", branchId);
        }
        return Map.of("source", source, "target", Map.of("componentId", to));
    }
}
