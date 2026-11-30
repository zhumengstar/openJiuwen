/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowmcp.FlowMcpEngine;
import com.openjiuwen.studio.dsl.flowmcp.RecordingMcpClient;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowMcpNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.testsupport.LinearWorkflowTestSupport;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Java port of mock paths from {@code test_flow_mcp.py} via {@link FlowMcpEngine}.
 *
 * @since 2026-08-26
 */

class WorkflowNodeMcpCasesTest {
    private static final List<Map<String, Object>> MOCK_CONTENT =
            List.of(Map.of("type", "text", "text", "mock mcp response"));

    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installMcp(RecordingMcpClient.withContent(MOCK_CONTENT));
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        return (Map<String, Object>) out.get("userFields");
    }

    private static Map<String, Object> mcpConf() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("type", "sse");
        conf.put("url", "http://localhost:3000/mcp");
        conf.put("name", "weather_mcp_server");
        conf.put("tool_name", "mock_tool");
        conf.put("description", "mock");
        conf.put(
                "arguments",
                List.of(Map.of(
                        "name", "query", "description", "q", "type", "string", "required", true, "method", "Body")));
        return conf;
    }

    @Nested
    class HandlerPath {
        @Test
        void invokePutsContentAndIsError() {
            ComponentExecutable exec =
                    new FlowMcpNode("m", mcpConf(), StudioEngineTestSupport.context("wf").testOverrides() != null
                            ? StudioEngineTestSupport.context("wf").testOverrides().mcpClient()
                            : null);
            Map<String, Object> fields =
                    uf(
                            exec.invoke(
                                    Map.of("userFields", Map.of("query", "hello world")),
                                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext()));
            assertThat(fields).containsEntry("isError", false).containsKey("content");
        }

        @Test
        void invalidConfigSurfaces() {
            ComponentExecutable exec = new FlowMcpNode("m", Map.of("tool", "x"),
                    StudioEngineTestSupport.context("wf").testOverrides() != null
                            ? StudioEngineTestSupport.context("wf").testOverrides().mcpClient()
                            : null);
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of("userFields", Map.of()),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void startMcpEnd_linear() {
            List<? extends com.openjiuwen.core.workflow.ComponentExecutable> wf = List.of(
                            FlowStartNode.fromConfigs("start", Map.of()),
                            new FlowMcpNode(
                                    "flow_mcp_node",
                                    mcpConf(),
                                    StudioEngineTestSupport.context("wf").testOverrides() != null
                                            ? StudioEngineTestSupport.context("wf").testOverrides().mcpClient()
                                            : null),
                            FlowEndNode.fromConfigs("end", Map.of("responseTemplate", "mcp ok")));
            Map<String, Object> out = LinearWorkflowTestSupport.executeLinear(wf,
                    StudioEngineTestSupport.context("wf_mcp_linear").variableScope(),
                            new LinearWorkflowTestSupport.ExecInputs(
                                    Map.of("userFields", Map.of("query", "hello world")), null, null));
            Map<String, Object> fields = uf(out);
            assertThat(fields).containsEntry("isError", false);
            assertThat(String.valueOf(fields.get("answer"))).contains("mcp ok");
        }

        @Test
        void aliasFlowMcp() {
            ComponentExecutable exec = new FlowMcpNode("m", mcpConf(),
                    StudioEngineTestSupport.context("wf").testOverrides() != null
                            ? StudioEngineTestSupport.context("wf").testOverrides().mcpClient()
                            : null);
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of("query", "q")),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("isError", false);
        }
    }
}
