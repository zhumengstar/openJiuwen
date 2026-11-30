/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;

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
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.exec.BranchRouteWiring;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.nodes.FlowIntentDetectionNode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Problem 7 / 断言 J: intentDetection classification must drive conditional edges
 * (only the matching downstream runs).
 *
 * @since 2026-09-03
 */
class FlowIntentRouteGraphTest {
    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installIntent(
                messages -> "{\"class\": \"分类1\", \"reason\": \"机票\"}");
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    @Test
    void intentBranchCondition_matchesPythonIrConverter() {
        assertThat(BranchRouteWiring.intentBranchClass("branch_1")).isEqualTo("分类1");
        assertThat(BranchRouteWiring.intentBranchCondition("intent", "branch_2"))
                .isEqualTo("${intent.result} == \"分类2\"");
    }

    @Test
    void onlyMatchingIntentTargetRuns_whenRoutesWiredWithoutFanOut() {
        AtomicBoolean flightRan = new AtomicBoolean(false);
        AtomicBoolean hotelRan = new AtomicBoolean(false);
        AtomicBoolean otherRan = new AtomicBoolean(false);
        WorkflowOutput out = invokeIntentRoute(flightRan, hotelRan, otherRan, "我想订机票");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flightRan.get()).as("branch_1 / 分类1 should run").isTrue();
        assertThat(hotelRan.get()).as("non-matching hotel must NOT run").isFalse();
        assertThat(otherRan.get()).as("non-matching other must NOT run").isFalse();
    }

    private static WorkflowOutput invokeIntentRoute(
            AtomicBoolean flightRan, AtomicBoolean hotelRan, AtomicBoolean otherRan, String query) {
        FlowIntentDetectionNode intent =
                StudioEngineTestSupport.createIntentDetectionNode(
                        "intent", intentConfigs(), StudioEngineTestSupport.context("wf").toolRegistry());
        BranchRouteWiring.registerRoutes(
                intent,
                "intent",
                List.of(
                        conn("intent", "branch_1", "flight_node"),
                        conn("intent", "branch_2", "hotel_node"),
                        conn("intent", "branch_0", "other_node")),
                intentConfigs());
        Workflow flow = new Workflow(new WorkflowCard("wf-intent", "intent-route"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        flow.addWorkflowComp("intent", intent, Map.of("input", "${start.query}"), null);
        flow.addWorkflowComp("flight_node", marker("flight_node", flightRan), null, null);
        flow.addWorkflowComp("hotel_node", marker("hotel_node", hotelRan), null, null);
        flow.addWorkflowComp("other_node", marker("other_node", otherRan), null, null);
        flow.setEndComp(
                "end",
                marker("end", new AtomicBoolean()),
                Map.of(
                        "fromFlight", "${flight_node.ok}",
                        "fromHotel", "${hotel_node.ok}",
                        "fromOther", "${other_node.ok}"),
                null);
        flow.addConnection("start", "intent");
        flow.addConnection("flight_node", "end");
        flow.addConnection("hotel_node", "end");
        flow.addConnection("other_node", "end");
        WorkflowSession session =
                new WorkflowSession("wf-intent", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", query), session, null);
    }

    private static Map<String, Object> intentConfigs() {
        return Map.of(
                "llm",
                Map.of(
                        "model",
                        Map.of(
                                "modelName", "gpt-test",
                                "modelType", "OpenAI",
                                "extension", Map.of("api_key", "k", "api_base", "http://localhost"))),
                "branches",
                List.of(
                        Map.of("id", "branch_0", "catalog", "其他意图"),
                        Map.of("id", "branch_1", "catalog", "机票预订"),
                        Map.of("id", "branch_2", "catalog", "酒店预订")),
                "prompt",
                "classify",
                "enableHistory",
                false,
                "enableInput",
                true);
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
}
