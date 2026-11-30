/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.studio.dsl.contract.EmptyToolRegistry;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Align Python FlowApi / convert_ir_to_card: when {@code arguments} is present it wins.
 * Disjoint canvas wiring must not switch the param catalog (Python reports 101743).
 *
 * @since 0.1.2
 */
class FlowApiArgumentsOnlyParityTest {
    /**
     * Disjoint wired inputs keep arguments catalog and do not call HTTP (101743).
     *
     * @throws Exception when the probe server fails to start
     */
    @Test
    void disjointWiredInputsKeepArgumentsAndDoNotInvokeHttp() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startJsonServer(hits, "{\"data\":\"ok\"}");
        try {
            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs(
                            "node_1727403791211",
                            realExportConfigs(localUrl(server)),
                            EmptyToolRegistry.INSTANCE);

            assertThatThrownBy(
                            () ->
                                    plugin.invoke(
                                            Map.of(
                                                    "userFields",
                                                    Map.of(
                                                            "query",
                                                            "q",
                                                            "location",
                                                            "probe-location")),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("101743");
            assertThat(hits.get()).isEqualTo(0);
            assertThat(
                            plugin.engine().params().stream()
                                    .map(FlowApiParam::name)
                                    .collect(Collectors.toList()))
                    .containsExactly("meetingRoom", "start", "end");
        } finally {
            server.stop(0);
        }
    }

    /**
     * Undeclared input key still reports 101743 with declared names.
     */
    @Test
    void undeclaredInputReportsKeyAndDeclaredNames() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("url", "http://127.0.0.1:9/unused");
        configs.put("method", "POST");
        configs.put("arguments", List.of(Map.of("name", "city", "type", "string")));
        configs.put(
                "userFields",
                Map.of("inputs", List.of(Map.of("id", "city", "type", "string"))));
        FlowPluginNode plugin =
                FlowPluginNode.fromConfigs("node_plugin", configs, EmptyToolRegistry.INSTANCE);
        assertThatThrownBy(
                        () ->
                                plugin.invoke(
                                        Map.of("userFields", Map.of("city", "sz", "extra", "x")),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101743")
                .hasMessageContaining("key=extra")
                .hasMessageContaining("declared=[city]");
    }

    /**
     * Empty {@code arguments} must not fall back to wired {@code userFields.inputs} (Python empty
     * params).
     */
    @Test
    void emptyArgumentsDoNotFallBackToWiredInputs() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("url", "http://127.0.0.1:9/unused");
        configs.put("method", "POST");
        configs.put("arguments", List.of());
        configs.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(
                                Map.of("id", "query", "type", "string"),
                                Map.of("id", "location", "type", "string"))));
        FlowPluginNode plugin =
                FlowPluginNode.fromConfigs("node_plugin", configs, EmptyToolRegistry.INSTANCE);
        assertThat(plugin.engine().params()).isEmpty();
        assertThatThrownBy(
                        () ->
                                plugin.invoke(
                                        Map.of(
                                                "userFields",
                                                Map.of("query", "q", "location", "here")),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101743");
    }

    /**
     * M2 (#406): boolean arguments follow Python {@code bool()} — {@code "false"} and {@code "0"}
     * are truthy, only the empty string, numeric zero and {@code None} are false.
     */
    @Test
    void booleanArgumentUsesPythonTruthiness() {
        assertThat(FlowApiTypeTransform.transform("node_plugin", "false", "boolean", "flag"))
                .isEqualTo(true);
        assertThat(FlowApiTypeTransform.transform("node_plugin", "0", "boolean", "flag"))
                .isEqualTo(true);
        assertThat(FlowApiTypeTransform.transform("node_plugin", "", "boolean", "flag"))
                .isEqualTo(false);
        assertThat(FlowApiTypeTransform.transform("node_plugin", 0, "boolean", "flag"))
                .isEqualTo(false);
        assertThat(FlowApiTypeTransform.transform("node_plugin", 2, "boolean", "flag"))
                .isEqualTo(true);
        assertThat(FlowApiTypeTransform.transform("node_plugin", null, "boolean", "flag"))
                .isEqualTo(false);
    }

    /**
     * Build IR configs with disjoint arguments vs wired inputs.
     *
     * @param url plugin endpoint
     * @return node configs
     */
    private static Map<String, Object> realExportConfigs(String url) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("url", url);
        configs.put("method", "POST");
        configs.put(
                "arguments",
                List.of(
                        Map.of("name", "meetingRoom", "type", "string"),
                        Map.of("name", "start", "type", "string"),
                        Map.of("name", "end", "type", "string")));
        configs.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(
                                Map.of("id", "query", "type", "string"),
                                Map.of("id", "location", "type", "string"))));
        configs.put("response", List.of(Map.of("name", "data", "type", "string")));
        return configs;
    }

    /**
     * Local URL for the in-process probe server.
     *
     * @param server probe server
     * @return base plugin URL
     */
    private static String localUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/plugin";
    }

    /**
     * Start a JSON HTTP probe that counts hits.
     *
     * @param hits hit counter
     * @param json response body
     * @return started server
     * @throws Exception when bind fails
     */
    private static HttpServer startJsonServer(AtomicInteger hits, String json) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    hits.incrementAndGet();
                    byte[] body = json.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.setExecutor(
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        return server;
    }
}
