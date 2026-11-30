/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.contract.EmptyToolRegistry;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SIT e5 follow-up: empty registry HTTP succeeds, parent End must carry plugin canary.
 *
 * @since 0.1.2
 */
class PluginToEndCanaryRouteTest {
    private static final String CANARY = "plugin-canary";
    private static final String API_ID = "435b4bc2-43f7-4611-988a-6a74921a43f8";

    @Test
    void pluginInvokeUserFieldsContainCanary() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startServer(hits, "\"" + CANARY + "\"");
        try {
            Map<String, Object> requestInfo = new LinkedHashMap<>();
            requestInfo.put("url", localUrl(server));
            requestInfo.put("method", "GET");
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("id", API_ID);
            configs.put("apiId", API_ID);
            configs.put("request_info", requestInfo);
            configs.put("arguments", List.of(Map.of("name", "query", "type", "string")));
            configs.put("response", List.of(Map.of("id", "result", "type", "string")));
            var plugin =
                    com.openjiuwen.studio.dsl.nodes.FlowPluginNode.fromConfigs(
                            "node_e5_plugin", configs, EmptyToolRegistry.INSTANCE);
            Object out =
                    plugin.invoke(
                            Map.of("userFields", Map.of("query", "q")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(hits.get()).isEqualTo(1);
            assertThat(String.valueOf(out)).contains(CANARY);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) out;
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) map.get("userFields");
            assertThat(uf)
                    .as("plugin userFields after HTTP")
                    .containsEntry("raw_output", "\"" + CANARY + "\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parentEndReceivesCanaryFromPluginRawOutput() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startServer(hits, "\"" + CANARY + "\"");
        try {
            Workflow flow =
                    StudioIrSdk.loadWorkflow(
                            parentIr(localUrl(server), "${node_e5_plugin.userFields.raw_output}"),
                            IrAssembleContext.builder()
                                    .workflowId("wf-e5-canary")
                                    .toolRegistry(EmptyToolRegistry.INSTANCE)
                                    .build());
            WorkflowOutput out = invoke(flow);
            assertThat(hits.get()).isEqualTo(1);
            assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
            assertThat(flatten(out.getResult())).contains(CANARY);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parentEndReceivesCanaryWhenBoundToResultAlias() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startServer(hits, "\"" + CANARY + "\"");
        try {
            Workflow flow =
                    StudioIrSdk.loadWorkflow(
                            parentIr(localUrl(server), "${node_e5_plugin.userFields.result}"),
                            IrAssembleContext.builder()
                                    .workflowId("wf-e5-result")
                                    .toolRegistry(EmptyToolRegistry.INSTANCE)
                                    .build());
            WorkflowOutput out = invoke(flow);
            assertThat(hits.get()).isEqualTo(1);
            assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
            assertThat(flatten(out.getResult()))
                    .as("End result alias must see plugin HTTP body canary")
                    .contains(CANARY);
        } finally {
            server.stop(0);
        }
    }

    private static WorkflowOutput invoke(Workflow flow) {
        WorkflowSession session =
                new WorkflowSession("wf-e5", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "rt-031-04-27-e5-query"), session, null);
    }

    private static Map<String, Object> parentIr(String url, String endResultRef) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-e5");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(startNode());
        components.add(pluginNode(url));
        components.add(endNode(endResultRef));
        ir.put("components", components);
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_e5_plugin"),
                        conn("node_e5_plugin", "node_end")));
        return ir;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put("configs", Map.of());
        n.put("inputs", Map.of());
        n.put("outputs", Map.of("systemFields", Map.of("query", "")));
        return n;
    }

    private static Map<String, Object> pluginNode(String url) {
        Map<String, Object> requestInfo = new LinkedHashMap<>();
        requestInfo.put("url", url);
        requestInfo.put("method", "GET");
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("id", API_ID);
        configs.put("apiId", API_ID);
        configs.put("name", "e5-plugin");
        configs.put("request_info", requestInfo);
        configs.put("arguments", List.of(Map.of("name", "query", "type", "string")));
        configs.put("response", List.of(Map.of("id", "result", "type", "string")));
        configs.put("userFields", Map.of("inputs", List.of(), "outputs", List.of()));
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_e5_plugin");
        n.put("type", "jiuwen.plugin");
        n.put("configs", configs);
        n.put("inputs", Map.of("userFields", Map.of()));
        // Studio export placeholder — must not wipe invoke bag after assembler fix.
        n.put("outputs", Map.of("userFields", Map.of("result", "")));
        return n;
    }

    private static Map<String, Object> endNode(String resultRef) {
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
                                                resultRef)),
                                "outputs",
                                List.of())));
        n.put("inputs", Map.of("userFields", Map.of("result", resultRef)));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> conn(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    private static String flatten(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof CharSequence cs) {
            return cs.toString();
        }
        if (result instanceof List<?> list) {
            return flattenList(list);
        }
        if (result instanceof Map<?, ?> m) {
            return flattenMap(m);
        }
        String fromBean = flattenBeanAccessors(result);
        if (!fromBean.isBlank()) {
            return fromBean;
        }
        return String.valueOf(result);
    }

    private static String flattenList(List<?> list) {
        StringBuilder sb = new StringBuilder();
        for (Object o : list) {
            sb.append(flatten(o));
        }
        return sb.toString();
    }

    private static String flattenMap(Map<?, ?> m) {
        List<String> preferred =
                List.of(
                        "responseContent",
                        "answer",
                        "result",
                        "response",
                        "payload",
                        "data",
                        "raw_output",
                        "body");
        for (String key : preferred) {
            Object v = m.get(key);
            String inner = flatten(v);
            if (!inner.isBlank()) {
                return inner;
            }
        }
        Object uf = m.get("userFields");
        if (uf != null) {
            String fromUf = flatten(uf);
            if (!fromUf.isBlank()) {
                return fromUf;
            }
        }
        StringBuilder all = new StringBuilder();
        m.values().forEach(v -> all.append(flatten(v)));
        return all.toString();
    }

    private static String flattenBeanAccessors(Object result) {
        String fromPayload = invokeFlatten(result, "getPayload");
        if (!fromPayload.isBlank()) {
            return fromPayload;
        }
        return invokeFlatten(result, "getData");
    }

    private static String invokeFlatten(Object target, String methodName) {
        try {
            Object value = target.getClass().getMethod(methodName).invoke(target);
            return flatten(value);
        } catch (ReflectiveOperationException ignored) {
            return "";
        }
    }

    private static String localUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/plugin/weather";
    }

    private static HttpServer startServer(AtomicInteger hits, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        return server;
    }
}
