/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.contract.EmptyToolRegistry;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Python {@code request_params._format_request_args} input_list parity for jiuwen.plugin Body.
 */
class FlowApiInputListParityTest {
    @Test
    void paramsWrapperInputList_readsCamelAndSnake() {
        assertThat(FlowApiEngine.paramsWrapperInputList(Map.of())).isFalse();
        assertThat(
                        FlowApiEngine.paramsWrapperInputList(
                                Map.of(
                                        "pluginDependency",
                                        Map.of("paramsWrapper", Map.of("inputList", true)))))
                .isTrue();
        assertThat(
                        FlowApiEngine.paramsWrapperInputList(
                                Map.of(
                                        "plugin_dependency",
                                        Map.of("params_wrapper", Map.of("input_list", true)))))
                .isTrue();
        assertThat(
                        FlowApiEngine.paramsWrapperInputList(
                                Map.of(
                                        "pluginDependency",
                                        Map.of("paramsWrapper", Map.of("inputList", false)))))
                .isFalse();
        assertThat(
                        FlowApiEngine.paramsWrapperInputList(
                                Map.of(
                                        "pluginDependency",
                                        Map.of("paramsWrapper", Map.of("inputList", "true")))))
                .isFalse();
    }

    @Test
    void wrapBodyParamsForInputList_objectOrSingleElementArray() {
        Map<String, Object> body = Map.of("city", "SZ");
        assertThat(FlowApiEngine.wrapBodyParamsForInputList(body, false)).isEqualTo(body);
        assertThat(FlowApiEngine.wrapBodyParamsForInputList(body, true))
                .isEqualTo(List.of(body));
    }

    @Test
    void outboundBody_defaultWithoutInputList_isObject() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCaptureServer(captured);
        try {
            invokePlugin(localUrl(server, "/plugin"), null);
            assertThat(captured.get()).isEqualTo("{\"city\":\"Shenzhen\"}");
            assertThat(captured.get()).doesNotStartWith("[");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void outboundBody_inputListFalse_isObject() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCaptureServer(captured);
        try {
            invokePlugin(
                    localUrl(server, "/plugin"),
                    Map.of(
                            "pluginDependency",
                            Map.of(
                                    "paramsWrapper",
                                    Map.of("inputList", false, "outputList", false))));
            assertThat(captured.get()).isEqualTo("{\"city\":\"Shenzhen\"}");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void outboundBody_inputListTrue_isSingleElementArray() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCaptureServer(captured);
        try {
            String path =
                    "/icbc/cocoa/json/com.icbc.rcs.nlp.SingleInteractService"
                            + "/1.0/searchInteractiveKnowledge";
            invokePlugin(
                    localUrl(server, path),
                    Map.of(
                            "pluginDependency",
                            Map.of(
                                    "paramsWrapper",
                                    Map.of("inputList", true, "outputList", false))));
            assertThat(captured.get()).isEqualTo("[{\"city\":\"Shenzhen\"}]");
            assertThat(captured.get()).startsWith("[").endsWith("]");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void outboundBody_explicitBodyTemplate_notWrappedByInputList() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCaptureServer(captured);
        try {
            Map<String, Object> configs = baseConfigs(localUrl(server, "/plugin"));
            configs.put("body", "{\"raw\":true}");
            configs.put(
                    "pluginDependency",
                    Map.of("paramsWrapper", Map.of("inputList", true, "outputList", false)));
            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs("node_plugin", configs, EmptyToolRegistry.INSTANCE);
            ComponentExecutable exec = plugin;
            exec.invoke(
                    Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(captured.get()).isEqualTo("{\"raw\":true}");
        } finally {
            server.stop(0);
        }
    }

    private static void invokePlugin(String url, Map<String, Object> dependency) throws Exception {
        Map<String, Object> configs = baseConfigs(url);
        if (dependency != null) {
            configs.putAll(dependency);
        }
        FlowPluginNode plugin =
                FlowPluginNode.fromConfigs("node_1783930300751", configs, EmptyToolRegistry.INSTANCE);
        plugin.invoke(
                Map.of("userFields", Map.of("city", "Shenzhen")),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
    }

    private static Map<String, Object> baseConfigs(String url) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("apiId", "435b4bc2-43f7-4611-988a-6a74921a43f8");
        configs.put("url", url);
        configs.put("method", "POST");
        configs.put(
                "arguments",
                List.of(Map.of("name", "city", "type", "string", "method", "Body")));
        configs.put("response", List.of(Map.of("name", "temp", "type", "number")));
        configs.put("userFields", Map.of("inputs", List.of(), "outputs", List.of()));
        return configs;
    }

    private static String localUrl(HttpServer server, String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private static HttpServer startCaptureServer(AtomicReference<String> captured) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = exchange.getRequestBody()) {
                in.transferTo(buf);
            }
            captured.set(buf.toString(StandardCharsets.UTF_8));
            byte[] bytes = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.setExecutor(
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        return server;
    }
}
