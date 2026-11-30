/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.studio.dsl.exec.BranchRouteWiring;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Problem 1: branch routes must drive Pregel via conditional edges, not fan-out
 * {@code addConnection} to every downstream node.
 *
 * <p>#406 M3: branch registration full order (declared → errorBranch → default →
 * unrecognized-last), no AlwaysTrue hijack from unrecognized ids, and one shared
 * select/router evaluation.
 *
 * @since 2026-09-03
 */
class FlowBranchRouteGraphTest {
    @Test
    void onlyMatchingBranchTargetRuns_whenRoutesWiredWithoutFanOutEdges() {
        AtomicBoolean msgRan = new AtomicBoolean(false);
        AtomicBoolean otherRan = new AtomicBoolean(false);

        Workflow flow = new Workflow(new WorkflowCard("wf-branch", "branch-route"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);

        Map<String, Object> routeConfigs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "branchId",
                                        "msg",
                                        "condition",
                                        "'message' in ${query}"),
                                Map.of("branchId", "default", "isDefault", true)));
        FlowBranchNode route = FlowBranchNode.fromConfigs("route", routeConfigs);
        // IR-style wiring: register routes, do NOT addConnection(route → *)
        BranchRouteWiring.registerRoutes(
                route,
                "route",
                List.of(
                        Map.of(
                                "source",
                                Map.of("componentId", "route", "branchId", "msg"),
                                "target",
                                Map.of("componentId", "msg_node")),
                        Map.of(
                                "source",
                                Map.of("componentId", "route", "branchId", "default"),
                                "target",
                                Map.of("componentId", "other_node"))),
                routeConfigs);
        assertThat(route.routesRegistered()).isTrue();

        flow.addWorkflowComp("route", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("msg_node", marker("msg_node", msgRan), null, null);
        flow.addWorkflowComp("other_node", marker("other_node", otherRan), null, null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of("fromMsg", "${msg_node.ok}", "fromOther", "${other_node.ok}"),
                null);

        flow.addConnection("start", "route");
        flow.addConnection("msg_node", "end");
        flow.addConnection("other_node", "end");

        WorkflowSession session =
                new WorkflowSession("wf-branch", null, null, InMemoryState.create(), null);
        WorkflowOutput out = flow.invoke(Map.of("query", "test message path"), session, null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(msgRan.get()).as("msg_node should run").isTrue();
        assertThat(otherRan.get()).as("other_node must NOT run").isFalse();
    }

    @Test
    void fanOutAddConnection_stillRunsAllTargets_demonstratingBugPattern() {
        AtomicBoolean msgRan = new AtomicBoolean(false);
        AtomicBoolean otherRan = new AtomicBoolean(false);

        Workflow flow = new Workflow(new WorkflowCard("wf-fanout", "fanout"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        FlowBranchNode route =
                FlowBranchNode.fromConfigs(
                        "route",
                        Map.of(
                                "branches",
                                List.of(
                                        Map.of(
                                                "branchId",
                                                "msg",
                                                "condition",
                                                "'message' in ${query}"),
                                        Map.of("branchId", "default", "isDefault", true))));
        // Even with routes registered, fan-out edges reproduce problem 1.
        route.registerRoute("msg", List.of("msg_node"));
        route.registerRoute("default", List.of("other_node"));
        flow.addWorkflowComp("route", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("msg_node", marker("msg_node", msgRan), null, null);
        flow.addWorkflowComp("other_node", marker("other_node", otherRan), null, null);
        flow.setEndComp("end", marker("end", new AtomicBoolean()), Map.of(), null);

        flow.addConnection("start", "route");
        flow.addConnection("route", "msg_node");
        flow.addConnection("route", "other_node");
        flow.addConnection("msg_node", "end");
        flow.addConnection("other_node", "end");

        WorkflowSession session =
                new WorkflowSession("wf-fanout", null, null, InMemoryState.create(), null);
        flow.invoke(Map.of("query", "test message path"), session, null);

        assertThat(msgRan.get()).isTrue();
        assertThat(otherRan.get()).as("fan-out edges run the non-matching target").isTrue();
    }

    /**
     * 断言 C2：多子句 AND 条件 + 多路 branch，图级只跑匹配下游（不对非匹配目标扇出）。
     */
    @Test
    void onlyMatchingTargetRuns_whenMultiConditionAndMultipleBranches() {
        AtomicBoolean msgRan = new AtomicBoolean(false);
        AtomicBoolean cardRan = new AtomicBoolean(false);
        AtomicBoolean defaultRan = new AtomicBoolean(false);
        String cardAnd =
                "(length(${query}) > 1) "
                        + "&& (length(${query}) >= 1) "
                        + "&& (length(${query}) < 100) "
                        + "&& (${query} == '你好') "
                        + "&& ('你' in ${query}) "
                        + "&& (is_not_empty(${query}))";
        WorkflowOutput out =
                invokeThreeWayBranch(
                        "wf-branch-c2",
                        "branch-multi",
                        cardAnd,
                        "你好",
                        new AtomicBoolean[] {msgRan, cardRan, defaultRan});
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(cardRan.get()).as("card multi-AND match should run").isTrue();
        assertThat(msgRan.get()).as("non-matching msg branch must NOT run").isFalse();
        assertThat(defaultRan.get()).as("default must NOT run when card matches").isFalse();
    }

    @Test
    void multiConditionMiss_routesToDefaultOnly() {
        AtomicBoolean msgRan = new AtomicBoolean(false);
        AtomicBoolean cardRan = new AtomicBoolean(false);
        AtomicBoolean defaultRan = new AtomicBoolean(false);
        String cardAnd = "(length(${query}) > 1) && (${query} == '你好') && ('你' in ${query})";
        WorkflowOutput out =
                invokeThreeWayBranch(
                        "wf-branch-c2-miss",
                        "branch-multi-miss",
                        cardAnd,
                        "hello",
                        new AtomicBoolean[] {msgRan, cardRan, defaultRan});
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(defaultRan.get()).as("default should run when no condition matches").isTrue();
        assertThat(msgRan.get()).isFalse();
        assertThat(cardRan.get()).isFalse();
    }

    /**
     * M1×M9（#406 收尾）：分支条件混合类型比较的失败码必须穿过 core 图边界。
     *
     * <p>oracle {@code _evaluate_ast} 把 TypeError 包成 {@code EXPRESSION_CONDITION_EVAL_ERROR}
     * (101624)；Java 侧经 {@code NodeExecutionException extends ExecutionError} 透传，core
     * {@code Vertex} / {@code Workflow.invoke} 不得再包一层把业务码吞掉。
     */
    @Test
    void branchConditionTypeError_surfacesBranchCodeAcrossCoreBoundary() {
        Workflow flow = new Workflow(new WorkflowCard("wf-branch-type", "branch-type"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        Map<String, Object> routeConfigs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "big", "condition", "${query} > 5"),
                                Map.of("branchId", "default", "isDefault", true)));
        FlowBranchNode route = FlowBranchNode.fromConfigs("route", routeConfigs);
        BranchRouteWiring.registerRoutes(
                route, "route", List.of(conn("route", "big", "n2")), routeConfigs);
        flow.addWorkflowComp("route", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("n2", marker("n2", new AtomicBoolean()), null, null);
        flow.setEndComp("end", marker("end", new AtomicBoolean()), Map.of(), null);
        flow.addConnection("start", "route");
        flow.addConnection("n2", "end");

        WorkflowSession session =
                new WorkflowSession("wf-branch-type", null, null, InMemoryState.create(), null);
        assertThatThrownBy(() -> flow.invoke(Map.of("query", "abc"), session, null))
                .isInstanceOf(NodeExecutionException.class)
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.errorCode() : -1)
                .isEqualTo(101624);
    }

    /**
     * Build and invoke a three-way branch workflow.
     *
     * @param wfId workflow id
     * @param wfName workflow name
     * @param cardAnd card-branch AND condition
     * @param query start query
     * @param ran markers: [0]=msg, [1]=card, [2]=default
     * @return workflow output
     */
    private static WorkflowOutput invokeThreeWayBranch(
            String wfId, String wfName, String cardAnd, String query, AtomicBoolean[] ran) {
        Workflow flow = new Workflow(new WorkflowCard(wfId, wfName));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        Map<String, Object> routeConfigs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "msg", "condition", "'message' in ${query}"),
                                Map.of("branchId", "card", "condition", cardAnd),
                                Map.of("branchId", "default", "isDefault", true)));
        FlowBranchNode route = FlowBranchNode.fromConfigs("route", routeConfigs);
        BranchRouteWiring.registerRoutes(
                route,
                "route",
                List.of(
                        conn("route", "msg", "msg_node"),
                        conn("route", "card", "card_node"),
                        conn("route", "default", "default_node")),
                routeConfigs);
        flow.addWorkflowComp("route", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("msg_node", marker("msg_node", ran[0]), null, null);
        flow.addWorkflowComp("card_node", marker("card_node", ran[1]), null, null);
        flow.addWorkflowComp("default_node", marker("default_node", ran[2]), null, null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of(
                        "fromMsg", "${msg_node.ok}",
                        "fromCard", "${card_node.ok}",
                        "fromDefault", "${default_node.ok}"),
                null);
        flow.addConnection("start", "route");
        flow.addConnection("msg_node", "end");
        flow.addConnection("card_node", "end");
        flow.addConnection("default_node", "end");
        WorkflowSession session = new WorkflowSession(wfId, null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", query), session, null);
    }

    /**
     * M3 ①（#406）：error lane 连接排在真实条件之前时不得劫持路由。
     *
     * <p>configs.branches 声明 [x-cond1, x-cond2]，连接序把 {@code x-errorBranch} 放在最前。
     * 全序排序后真实条件先注册，命中流量必须走 cond1/cond2 而非 error lane。
     */
    @Test
    void errorLaneListedFirstInConnections_doesNotHijackRoutes() {
        AtomicBoolean[] msgCase = freshMarkers();
        invokeErrorLaneFlow("wf-branch-m3-err", "msg query", msgCase);
        assertThat(msgCase[0].get()).as("cond1-matching traffic must reach cond1 lane").isTrue();
        assertThat(msgCase[1].get()).isFalse();
        assertThat(msgCase[2].get()).as("error lane must NOT hijack matching traffic").isFalse();
        assertThat(msgCase[3].get()).isFalse();

        AtomicBoolean[] cardCase = freshMarkers();
        invokeErrorLaneFlow("wf-branch-m3-err", "card query", cardCase);
        assertThat(cardCase[1].get()).as("cond2-matching traffic must reach cond2 lane").isTrue();
        assertThat(cardCase[0].get()).isFalse();
        assertThat(cardCase[2].get()).as("error lane must NOT hijack matching traffic").isFalse();
        assertThat(cardCase[3].get()).isFalse();
    }

    /**
     * M3 ①（补）：无命中流量按全序落到 error lane（error 层在 default 之前，对齐
     * Python {@code _branch_registration_sort_key} (1,0) &lt; (2,0)）。
     */
    @Test
    void errorLaneCatchesNoMatchTraffic_beforeDefaultLane() {
        AtomicBoolean[] ran = freshMarkers();
        WorkflowOutput out = invokeErrorLaneFlow("wf-branch-m3-err-miss", "zzz", ran);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(ran[2].get()).as("error lane catches no-match traffic (tier before default)")
                .isTrue();
        assertThat(ran[0].get()).isFalse();
        assertThat(ran[1].get()).isFalse();
        assertThat(ran[3].get()).as("default is pre-empted by the error lane (oracle order)")
                .isFalse();
    }

    /**
     * M3 ②（#406）：configs.branches 声明序优先于连接出现序。
     *
     * <p>branches 声明 [x-b2, x-b1]（b2 在前），连接里 b1 的边更早出现；两条件同真时必须
     * 走 b2（声明序决定 if/elseIf 求值顺序）。
     */
    @Test
    void declarationOrderWinsOverConnectionOrder_whenBothConditionsTrue() {
        AtomicBoolean b2Ran = new AtomicBoolean(false);
        AtomicBoolean b1Ran = new AtomicBoolean(false);
        WorkflowOutput out = invokeDeclarationOrderFlow("card query", b2Ran, b1Ran);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(b2Ran.get()).as("declared-first b2 must win when both conditions are true")
                .isTrue();
        assertThat(b1Ran.get()).as("b1 listed earlier in connections must not pre-empt b2")
                .isFalse();
    }

    /**
     * M3 ③（#406）：多条件同真时，节点输出的 branchId / routeTargets 与实际路由一致。
     *
     * <p>路由走声明在前的 x-b2；下游可见的 {@code ${x.branchId}} 与直连调用产出的
     * {@code branchId}/{@code routeTargets} 都必须指向同一条真实路由。
     */
    @Test
    void selectPayloadAgreesWithActualRouting_whenMultipleConditionsTrue() {
        AtomicBoolean b2Ran = new AtomicBoolean(false);
        AtomicBoolean b1Ran = new AtomicBoolean(false);
        AtomicBoolean defaultRan = new AtomicBoolean(false);
        Map<String, Object> captured = new LinkedHashMap<>();
        WorkflowOutput out =
                invokeSelectConsistencyFlow("card query", captured, b2Ran, b1Ran, defaultRan);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(b2Ran.get()).as("router must fire the declared-first true branch").isTrue();
        assertThat(b1Ran.get()).isFalse();
        assertThat(defaultRan.get()).isFalse();
        assertThat(captured.get("gotBranchId"))
                .as("payload branchId seen downstream must equal the fired route id")
                .isEqualTo("x-b2");

        FlowBranchNode direct = wiredSelectNode();
        @SuppressWarnings("unchecked")
        Map<String, Object> payload =
                (Map<String, Object>)
                        direct.invoke(
                                Map.of("userFields", Map.of("query", "card query")),
                                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(payload.get("branchId")).isEqualTo("x-b2");
        assertThat(payload.get("routeTargets"))
                .as("routeTargets must be the fired lane's targets")
                .isEqualTo(List.of("b2_node"));
    }

    /**
     * 全序比较器单测：声明序 → errorBranch → default → 未识别（排最后）。
     */
    @Test
    void registrationOrder_sortsDeclaredErrorDefaultUnrecognized() {
        Map<String, Object> configs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("id", "x-b2", "boolExpression", "true"),
                                Map.of("id", "x-b1", "boolExpression", "true")));
        List<String> ids =
                new ArrayList<>(
                        List.of("x-default", "x-errorBranch", "x-unknown", "x-b1", "x-b2"));
        ids.sort(BranchRouteWiring.registrationOrder("x", configs));
        assertThat(ids)
                .containsExactly("x-b2", "x-b1", "x-errorBranch", "x-default", "x-unknown");
    }

    /**
     * 全序比较器单测：未声明的 -if / -elseIf-N 按 pattern 序号排；同 key 平局保持
     * 连接出现序（对齐 Python 稳定 sort）；@@ 变体进 error 层。
     */
    @Test
    void registrationOrder_ranksUndeclaredIfElseIfByPatternIndex() {
        Map<String, Object> configs =
                Map.of("branches", List.of(Map.of("id", "x-declared", "boolExpression", "true")));
        List<String> ids =
                new ArrayList<>(
                        List.of(
                                "x-elseIf-2",
                                "x-if",
                                "x-elseIf-1",
                                "x-declared",
                                "x@@branch_1",
                                "x-unknown"));
        ids.sort(BranchRouteWiring.registrationOrder("x", configs));
        assertThat(ids)
                .containsExactly(
                        "x-if",
                        "x-declared",
                        "x-elseIf-1",
                        "x-elseIf-2",
                        "x@@branch_1",
                        "x-unknown");
    }

    /**
     * I1（#406 M3 fix）：default lane 触发时 payload branchId 为 Python 字面量
     * {@code "default"}（branch.py:72/76——无 boolExpression 分支输出
     * {@code branch.get("default", "default")}，连 {@code node_xxx-default} 形态亦然）。
     */
    @Test
    void defaultLaneFires_payloadBranchIdIsPythonDefaultLiteral() {
        AtomicBoolean ifRan = new AtomicBoolean(false);
        AtomicBoolean defaultRan = new AtomicBoolean(false);
        Map<String, Object> captured = new LinkedHashMap<>();
        Workflow flow = new Workflow(new WorkflowCard("wf-branch-i1-def", "branch-i1-default"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        FlowBranchNode route = wiredPythonDefaultNode();
        flow.addWorkflowComp("node_x", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("if_node", marker("if_node", ifRan), null, null);
        flow.addWorkflowComp(
                "default_node",
                capturingMarker("default_node", defaultRan, captured),
                Map.of("gotBranchId", "${node_x.branchId}"),
                null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of("fromIf", "${if_node.ok}", "fromDefault", "${default_node.ok}"),
                null);
        flow.addConnection("start", "node_x");
        flow.addConnection("if_node", "end");
        flow.addConnection("default_node", "end");
        WorkflowSession session =
                new WorkflowSession("wf-branch-i1-def", null, null, InMemoryState.create(), null);
        WorkflowOutput out = flow.invoke(Map.of("query", "zzz no match"), session, null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(defaultRan.get()).as("no-match traffic must fire the default lane").isTrue();
        assertThat(ifRan.get()).isFalse();
        assertThat(captured.get("gotBranchId"))
                .as("downstream must read the Python default literal, not the route id")
                .isEqualTo("default");

        FlowBranchNode direct = wiredPythonDefaultNode();
        @SuppressWarnings("unchecked")
        Map<String, Object> payload =
                (Map<String, Object>)
                        direct.invoke(
                                Map.of("userFields", Map.of("query", "zzz no match")),
                                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(payload.get("branchId")).isEqualTo("default");
        assertThat(payload.get("routeTargets"))
                .as("routeTargets still describe the fired lane")
                .isEqualTo(List.of("default_node"));
    }

    /**
     * I1（#406 M3 fix）：条件分支命中时 payload branchId 为声明 id（branch.py:69
     * {@code branch["id"]}），连接 id（{@code x-vip} → 声明 {@code vip}）不得外泄。
     */
    @Test
    void conditionalLaneFires_payloadBranchIdIsDeclaredId_notConnectionId() {
        AtomicBoolean vipRan = new AtomicBoolean(false);
        AtomicBoolean defaultRan = new AtomicBoolean(false);
        Map<String, Object> captured = new LinkedHashMap<>();
        Workflow flow = new Workflow(new WorkflowCard("wf-branch-i1-decl", "branch-i1-declared"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        FlowBranchNode route = wiredDeclaredIdNode();
        flow.addWorkflowComp("x", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp(
                "vip_node",
                capturingMarker("vip_node", vipRan, captured),
                Map.of("gotBranchId", "${x.branchId}"),
                null);
        flow.addWorkflowComp("default_node", marker("default_node", defaultRan), null, null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of("fromVip", "${vip_node.ok}", "fromDefault", "${default_node.ok}"),
                null);
        flow.addConnection("start", "x");
        flow.addConnection("vip_node", "end");
        flow.addConnection("default_node", "end");
        WorkflowSession session =
                new WorkflowSession("wf-branch-i1-decl", null, null, InMemoryState.create(), null);
        WorkflowOutput out = flow.invoke(Map.of("query", "card query"), session, null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(vipRan.get()).isTrue();
        assertThat(defaultRan.get()).isFalse();
        assertThat(captured.get("gotBranchId"))
                .as("payload branchId must be the declared id, not the connection id")
                .isEqualTo("vip");

        FlowBranchNode direct = wiredDeclaredIdNode();
        @SuppressWarnings("unchecked")
        Map<String, Object> payload =
                (Map<String, Object>)
                        direct.invoke(
                                Map.of("userFields", Map.of("query", "card query")),
                                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(payload.get("branchId")).isEqualTo("vip");
        assertThat(payload.get("routeTargets")).isEqualTo(List.of("vip_node"));
    }

    /**
     * Node factory for the default-literal scenario: real fixture shape — declarations
     * and connections both use {@code node_x-if} / {@code node_x-default}, with the
     * default edge listed FIRST (adversarial connection order).
     *
     * @return wired branch node (fresh instance per call)
     */
    private static FlowBranchNode wiredPythonDefaultNode() {
        Map<String, Object> configs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "branchId",
                                        "node_x-if",
                                        "condition",
                                        "'card' in ${query}"),
                                Map.of("branchId", "node_x-default", "isDefault", true)));
        FlowBranchNode route = FlowBranchNode.fromConfigs("node_x", configs);
        BranchRouteWiring.registerRoutes(
                route,
                "node_x",
                List.of(
                        conn("node_x", "node_x-default", "default_node"),
                        conn("node_x", "node_x-if", "if_node")),
                configs);
        return route;
    }

    /**
     * Node factory for the declared-id scenario: declaration uses the short id
     * {@code vip} while the connection uses {@code x-vip} (findDef suffix match).
     *
     * @return wired branch node (fresh instance per call)
     */
    private static FlowBranchNode wiredDeclaredIdNode() {
        Map<String, Object> configs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "vip", "condition", "'card' in ${query}"),
                                Map.of("branchId", "x-default", "isDefault", true)));
        FlowBranchNode route = FlowBranchNode.fromConfigs("x", configs);
        BranchRouteWiring.registerRoutes(
                route,
                "x",
                List.of(conn("x", "x-vip", "vip_node"), conn("x", "x-default", "default_node")),
                configs);
        return route;
    }

    private static AtomicBoolean[] freshMarkers() {
        return new AtomicBoolean[] {
            new AtomicBoolean(false),
            new AtomicBoolean(false),
            new AtomicBoolean(false),
            new AtomicBoolean(false)
        };
    }

    /**
     * Build and invoke the error-lane flow: branches declare [x-cond1, x-cond2], the
     * connections list the error lane FIRST (adversarial order).
     *
     * @param wfId workflow id
     * @param query start query
     * @param ran markers: [0]=cond1, [1]=cond2, [2]=error, [3]=default
     * @return workflow output
     */
    private static WorkflowOutput invokeErrorLaneFlow(String wfId, String query, AtomicBoolean[] ran) {
        Workflow flow = new Workflow(new WorkflowCard(wfId, "branch-m3-error-lane"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        Map<String, Object> configs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "x-cond1", "condition", "'msg' in ${query}"),
                                Map.of("branchId", "x-cond2", "condition", "'card' in ${query}")));
        FlowBranchNode route = FlowBranchNode.fromConfigs("x", configs);
        BranchRouteWiring.registerRoutes(
                route,
                "x",
                List.of(
                        conn("x", "x-errorBranch", "err_node"),
                        conn("x", "x-cond1", "cond1_node"),
                        conn("x", "x-cond2", "cond2_node"),
                        conn("x", "x-default", "default_node")),
                configs);
        flow.addWorkflowComp("x", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("cond1_node", marker("cond1_node", ran[0]), null, null);
        flow.addWorkflowComp("cond2_node", marker("cond2_node", ran[1]), null, null);
        flow.addWorkflowComp("err_node", marker("err_node", ran[2]), null, null);
        flow.addWorkflowComp("default_node", marker("default_node", ran[3]), null, null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of(
                        "fromCond1", "${cond1_node.ok}",
                        "fromCond2", "${cond2_node.ok}",
                        "fromErr", "${err_node.ok}",
                        "fromDefault", "${default_node.ok}"),
                null);
        flow.addConnection("start", "x");
        flow.addConnection("cond1_node", "end");
        flow.addConnection("cond2_node", "end");
        flow.addConnection("err_node", "end");
        flow.addConnection("default_node", "end");
        WorkflowSession session = new WorkflowSession(wfId, null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", query), session, null);
    }

    /**
     * Build and invoke the declaration-vs-connection order flow: branches declare
     * [x-b2, x-b1] (b2 first), the connections list b1's edge FIRST.
     *
     * @param query start query
     * @param b2Ran marker for the b2 lane
     * @param b1Ran marker for the b1 lane
     * @return workflow output
     */
    private static WorkflowOutput invokeDeclarationOrderFlow(
            String query, AtomicBoolean b2Ran, AtomicBoolean b1Ran) {
        Workflow flow = new Workflow(new WorkflowCard("wf-branch-m3-decl", "branch-m3-decl"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        Map<String, Object> configs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "x-b2", "condition", "'card' in ${query}"),
                                Map.of("branchId", "x-b1", "condition", "is_not_empty(${query})")));
        FlowBranchNode route = FlowBranchNode.fromConfigs("x", configs);
        BranchRouteWiring.registerRoutes(
                route,
                "x",
                List.of(conn("x", "x-b1", "b1_node"), conn("x", "x-b2", "b2_node")),
                configs);
        flow.addWorkflowComp("x", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("b1_node", marker("b1_node", b1Ran), null, null);
        flow.addWorkflowComp("b2_node", marker("b2_node", b2Ran), null, null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of("fromB1", "${b1_node.ok}", "fromB2", "${b2_node.ok}"),
                null);
        flow.addConnection("start", "x");
        flow.addConnection("b1_node", "end");
        flow.addConnection("b2_node", "end");
        WorkflowSession session =
                new WorkflowSession("wf-branch-m3-decl", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", query), session, null);
    }

    /**
     * Node factory for the select/router consistency scenario: branches declare
     * [x-b2, x-b1, default], the connections list b1's edge FIRST.
     *
     * @return wired branch node (fresh instance per call)
     */
    private static FlowBranchNode wiredSelectNode() {
        Map<String, Object> configs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of("branchId", "x-b2", "condition", "'card' in ${query}"),
                                Map.of("branchId", "x-b1", "condition", "is_not_empty(${query})"),
                                Map.of("branchId", "x-default", "isDefault", true)));
        FlowBranchNode route = FlowBranchNode.fromConfigs("x", configs);
        BranchRouteWiring.registerRoutes(
                route,
                "x",
                List.of(
                        conn("x", "x-b1", "b1_node"),
                        conn("x", "x-b2", "b2_node"),
                        conn("x", "x-default", "default_node")),
                configs);
        return route;
    }

    /**
     * Build and invoke the select/router consistency flow; the b2 lane captures the
     * branch node payload fields via input templates.
     *
     * @param query start query
     * @param captured captured inputs of the b2 lane marker (gotBranchId)
     * @param b2Ran marker for the b2 lane
     * @param b1Ran marker for the b1 lane
     * @param defaultRan marker for the default lane
     * @return workflow output
     */
    private static WorkflowOutput invokeSelectConsistencyFlow(
            String query,
            Map<String, Object> captured,
            AtomicBoolean b2Ran,
            AtomicBoolean b1Ran,
            AtomicBoolean defaultRan) {
        Workflow flow = new Workflow(new WorkflowCard("wf-branch-m3-sel", "branch-m3-select"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        FlowBranchNode route = wiredSelectNode();
        flow.addWorkflowComp("x", route, Map.of("query", "${start.query}"), null);
        flow.addWorkflowComp("b1_node", marker("b1_node", b1Ran), null, null);
        flow.addWorkflowComp(
                "b2_node",
                capturingMarker("b2_node", b2Ran, captured),
                Map.of("gotBranchId", "${x.branchId}"),
                null);
        flow.addWorkflowComp("default_node", marker("default_node", defaultRan), null, null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of(
                        "fromB1", "${b1_node.ok}",
                        "fromB2", "${b2_node.ok}",
                        "fromDefault", "${default_node.ok}"),
                null);
        flow.addConnection("start", "x");
        flow.addConnection("b1_node", "end");
        flow.addConnection("b2_node", "end");
        flow.addConnection("default_node", "end");
        WorkflowSession session =
                new WorkflowSession("wf-branch-m3-sel", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", query), session, null);
    }

    private static Map<String, Object> conn(String sourceId, String branchId, String targetId) {
        return Map.of(
                "source",
                Map.of("componentId", sourceId, "branchId", branchId),
                "target",
                Map.of("componentId", targetId));
    }

    private static WorkflowComponent marker(String id, AtomicBoolean ran) {
        return new AbstractStudioNode(id, "test.marker") {
            @Override
            protected NodePayload doInvoke(
                    Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
                ran.set(true);
                return NodePayload.ofFields(Map.of("ok", true));
            }
        };
    }

    private static WorkflowComponent capturingMarker(
            String id, AtomicBoolean ran, Map<String, Object> captured) {
        return new AbstractStudioNode(id, "test.marker") {
            @Override
            protected NodePayload doInvoke(
                    Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
                ran.set(true);
                captured.putAll(inputs);
                return NodePayload.ofFields(Map.of("ok", true));
            }
        };
    }
}
