/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.contract.EmptyToolRegistry;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.openjiuwen.studio.dsl.support.InMemoryToolRegistry;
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

/**
 * FEAT-031 ISSUE K: empty tool registry must fall back to IR {@code url}.
 *
 * @since 0.1.2
 */
class FlowApiEmptyRegistryUrlTest {
    private static final String API_ID = "435b4bc2-43f7-4611-988a-6a74921a43f8";

    @Test
    void emptyRegistryWithUrlInvokesHttpOnce() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startJsonServer(hits, "{\"temp\":26}");
        try {
            Map<String, Object> configs = pluginConfigs(localUrl(server, "/plugin/weather"));
            FlowPluginNode plugin = FlowPluginNode.fromConfigs("node_plugin", configs, EmptyToolRegistry.INSTANCE);
            ComponentExecutable exec = plugin;
            exec.invoke(
                    Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(hits.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void registryHitSkipsIrUrl() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startJsonServer(hits, "{}");
        try {
            Tool tool = mock(Tool.class);
            when(tool.invoke(any(), any()))
                    .thenReturn(Map.of("errCode", 0, "data", Map.of("temp", 26)));
            InMemoryToolRegistry registry = new InMemoryToolRegistry();
            registry.register(API_ID, tool);
            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs(
                            "node_plugin", pluginConfigs(localUrl(server, "/unused")), registry);
            plugin.invoke(
                    Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(hits.get()).isEqualTo(0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void studioExportNestedRequestInfoUrlInvokesHttpOnce() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startJsonServer(hits, "{\"temp\":26}");
        try {
            Map<String, Object> configs = studioExportConfigs(localUrl(server, "/e5/weather"), true);
            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs("node_e5_plugin", configs, EmptyToolRegistry.INSTANCE);
            plugin.invoke(
                    Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(hits.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void studioExportIdOnlyNestedRequestInfoUrlInvokesHttpOnce() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startJsonServer(hits, "{\"temp\":26}");
        try {
            Map<String, Object> configs = studioExportConfigs(localUrl(server, "/e5/id-only"), false);
            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs("node_e5_plugin", configs, EmptyToolRegistry.INSTANCE);
            plugin.invoke(
                    Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(hits.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void studioExportRequestInfoJsonStringUrlInvokesHttpOnce() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = startJsonServer(hits, "{\"temp\":26}");
        try {
            Map<String, Object> configs = studioExportConfigs(localUrl(server, "/e5/json-string"), true);
            configs.put(
                    "request_info",
                    "{\"url\":\""
                            + localUrl(server, "/e5/json-string")
                            + "\",\"method\":\"POST\"}");
            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs("node_e5_plugin", configs, EmptyToolRegistry.INSTANCE);
            plugin.invoke(
                    Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(hits.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyRegistryWithoutUrlFailsWithDiagnostic() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("apiId", API_ID);
        configs.put("id", API_ID);
        configs.put("method", "POST");
        assertThatThrownBy(
                        () -> FlowPluginNode.fromConfigs("node_plugin", configs, EmptyToolRegistry.INSTANCE)
                                .invoke(
                                        Map.of("userFields", Map.of()),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("cannot find apiId[" + API_ID + "]")
                .hasMessageContaining("no IR url");
    }

    /**
     * Studio-like plugin configs with explicit apiId plus IR url.
     *
     * @param url HTTP url
     * @return configs
     */
    private static Map<String, Object> pluginConfigs(String url) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("apiId", API_ID);
        configs.put("id", API_ID);
        configs.put("url", url);
        configs.put("method", "POST");
        configs.put("headers", Map.of("Content-Type", "application/json"));
        configs.put("arguments", List.of(Map.of("name", "city", "type", "string")));
        configs.put("response", List.of(Map.of("name", "temp", "type", "number")));
        return configs;
    }

    /**
     * Real Studio export: plugin UUID on {@code id}/{@code apiId}, HTTP target under
     * {@code request_info}, not top-level {@code url}.
     *
     * @param url controlled endpoint
     * @param withApiId whether to set explicit {@code apiId} (SIT e5 does)
     * @return configs
     */
    private static Map<String, Object> studioExportConfigs(String url, boolean withApiId) {
        Map<String, Object> requestInfo = new LinkedHashMap<>();
        requestInfo.put("url", url);
        requestInfo.put("method", "POST");
        requestInfo.put("headers", Map.of("Content-Type", "application/json"));
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("id", API_ID);
        if (withApiId) {
            configs.put("apiId", API_ID);
        }
        configs.put("name", "e5-plugin");
        configs.put("description", "controlled external call");
        configs.put("request_info", requestInfo);
        configs.put("arguments", List.of(Map.of("name", "city", "type", "string")));
        configs.put("response", List.of(Map.of("name", "temp", "type", "number")));
        configs.put("userFields", Map.of("inputs", List.of(), "outputs", List.of()));
        return configs;
    }

    /**
     * Local url for the ephemeral server.
     *
     * @param server http server
     * @param path path
     * @return url
     */
    private static String localUrl(HttpServer server, String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    /**
     * Start a JSON responder that counts hits.
     *
     * @param hits hit counter
     * @param json response body
     * @return server
     * @throws Exception bind failure
     */
    private static HttpServer startJsonServer(AtomicInteger hits, String json) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        return server;
    }
}
