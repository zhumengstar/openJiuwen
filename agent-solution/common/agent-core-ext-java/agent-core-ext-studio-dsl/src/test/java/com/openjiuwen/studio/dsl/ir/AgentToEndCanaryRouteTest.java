/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.studio.dsl.contract.EmptyToolRegistry;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentEngine;
import com.openjiuwen.studio.dsl.nodes.FlowAggregateNode;
import com.openjiuwen.studio.dsl.nodes.FlowAgentNode;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SIT e2 follow-up: Agent executes, but parent End must carry model canary via
 * {@code ${node_agent.userFields.raw_output}} → Aggregate {@code group1}.
 *
 * @since 0.1.2
 */
class AgentToEndCanaryRouteTest {
    private static final String CANARY = "rt-031-04-27-e2-model-canary";

    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installFlowAgent(new FlowAgentEngine.ReactBridge() {
            @Override
            public Map<String, Object> invoke(Map<String, Object> mappedInputs) {
                return Map.of("output", CANARY, "result_type", "answer");
            }

            @Override
            public Iterator<Object> stream(Map<String, Object> mappedInputs) {
                return List.of().iterator();
            }
        });
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    @Test
    void agentUserFieldsExposeRawOutputAlias() {
        FlowAgentNode agent =
                StudioEngineTestSupport.createFlowAgentNode(
                        "node_agent_a", agentConf(), EmptyToolRegistry.INSTANCE);
        Object out =
                agent.invoke(
                        Map.of("userFields", Map.of("query", "hi")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) ((Map<String, Object>) out).get("userFields");
        assertThat(uf)
                .containsEntry("output", CANARY)
                .containsEntry("raw_output", CANARY)
                .containsEntry("result", CANARY);
    }

    @Test
    void parentEndReceivesCanaryViaAggRawOutput() {
        Workflow flow = wireAgentAggEndFlow();
        WorkflowSession session =
                new WorkflowSession("wf-e2-canary", null, null, InMemoryState.create(), null);
        WorkflowOutput out = flow.invoke(Map.of("query", "ab"), session, null);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult())).contains(CANARY);
    }

    private static Workflow wireAgentAggEndFlow() {
        FlowAgentNode agent =
                StudioEngineTestSupport.createFlowAgentNode(
                        "node_agent_a", agentConf(), EmptyToolRegistry.INSTANCE);
        FlowAggregateNode agg =
                FlowAggregateNode.fromConfigs(
                        "node_agg",
                        Map.of(
                                "mode",
                                "first-non-null",
                                "groups",
                                Map.of("group1", List.of("a", "b"))));
        FlowEndNode end =
                FlowEndNode.fromConfigs(
                        "node_end",
                        Map.of(
                                "responseTemplate",
                                "{{result}}",
                                "userFields",
                                Map.of(
                                        "inputs",
                                        List.of(Map.of("id", "result", "type", "string")),
                                        "outputs",
                                        List.of())));
        Workflow flow = new Workflow(new WorkflowCard("wf-e2-canary", "e2"));
        flow.setStartComp("node_start", new Start(), Map.of("query", "${query}"), null);
        flow.addWorkflowComp(
                "node_agent_a",
                agent,
                Map.of("userFields", Map.of("query", "${node_start.query}")),
                null);
        flow.addWorkflowComp(
                "node_agg",
                agg,
                Map.of(
                        "userFields",
                        Map.of("a", "${node_agent_a.userFields.raw_output}", "b", "")),
                null);
        flow.setEndComp(
                "node_end",
                end,
                Map.of("userFields", Map.of("result", "${node_agg.userFields.group1}")),
                null);
        flow.addConnection("node_start", "node_agent_a");
        flow.addConnection("node_agent_a", "node_agg");
        flow.addConnection("node_agg", "node_end");
        return flow;
    }

    @Test
    void irAssembler_agentOutputsSchemaIsNull() throws Exception {
        Map<String, Object> ir = agentLinearIr();
        Workflow workflow =
                StudioIrSdk.loadWorkflow(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("wf-agent-out")
                                .toolRegistry(EmptyToolRegistry.INSTANCE)
                                .build());
        assertThat(compOutputsSchema(workflow, "node_agent_a"))
                .as("Agent outputs_schema placeholders must not wipe invoke bag")
                .isNull();
    }

    private static Map<String, Object> agentConf() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("max_iteration", 3);
        conf.put("system_prompt", "You are AgentA");
        conf.put(
                "llm_config",
                Map.of(
                        "model_name",
                        "gpt-test",
                        "model_provider",
                        "openai",
                        "api_key",
                        "k",
                        "api_base",
                        "http://localhost"));
        return conf;
    }

    private static Map<String, Object> agentLinearIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-agent-out");
        ir.put("components", List.of(startComp(), agentComp(), endComp()));
        ir.put("connections", List.of(edge("node_start", "node_agent_a"), edge("node_agent_a", "node_end")));
        return ir;
    }

    private static Map<String, Object> startComp() {
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("id", "node_start");
        start.put("type", "jiuwen.start");
        start.put("configs", Map.of());
        start.put("inputs", Map.of());
        start.put("outputs", Map.of("systemFields", Map.of("query", "")));
        return start;
    }

    private static Map<String, Object> agentComp() {
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("id", "node_agent_a");
        agent.put("type", "jiuwen.LLMReAct");
        agent.put("configs", agentConf());
        agent.put("inputs", Map.of("userFields", Map.of("query", "${node_start.query}")));
        agent.put("outputs", Map.of("userFields", Map.of("raw_output", "", "output", "")));
        return agent;
    }

    private static Map<String, Object> endComp() {
        Map<String, Object> end = new LinkedHashMap<>();
        end.put("id", "node_end");
        end.put("type", "jiuwen.end");
        end.put(
                "configs",
                Map.of(
                        "responseTemplate",
                        "{{result}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "result",
                                                "type",
                                                "string",
                                                "value",
                                                "${node_agent_a.userFields.raw_output}")),
                                "outputs",
                                List.of())));
        end.put(
                "inputs",
                Map.of("userFields", Map.of("result", "${node_agent_a.userFields.raw_output}")));
        return end;
    }

    private static Map<String, Object> edge(String from, String to) {
        return Map.of(
                "source",
                Map.of("componentId", from),
                "target",
                Map.of("componentId", to));
    }

    private static Object compOutputsSchema(Workflow workflow, String compId) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof com.openjiuwen.core.workflow.BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        com.openjiuwen.core.workflow.NodeSpec nodeConfig = internal.getConfig().getSpec().getCompConfigs().get(compId);
        assertThat(nodeConfig).as("agent NodeConfig").isNotNull();
        assertThat(nodeConfig.getIoConfigs()).isNotNull();
        return nodeConfig.getIoConfigs().getOutputsSchema();
    }

    private static String flatten(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof CharSequence cs) {
            return cs.toString();
        }
        if (result instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object o : list) {
                sb.append(flatten(o));
            }
            return sb.toString();
        }
        if (result instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder();
            for (Object v : map.values()) {
                sb.append(flatten(v));
            }
            return sb.toString();
        }
        return String.valueOf(result);
    }
}
