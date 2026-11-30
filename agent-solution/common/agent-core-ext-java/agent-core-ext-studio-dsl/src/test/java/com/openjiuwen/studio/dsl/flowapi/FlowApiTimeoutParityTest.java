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
import com.sun.net.httpserver.HttpExchange;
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

/**
 * M18 parity: FlowApi HTTP timeout — oracle {@code REQUEST_TIME_OUT = 50} s with a
 * {@code PLUGIN_REQUEST_TIMEOUT} (seconds) env override.
 *
 * <p>Chain: IR {@code timeoutMs} (milliseconds) &gt; env {@code STUDIO_DSL_API_REQUEST_TIMEOUT}
 * (seconds) &gt; 50_000 ms default.
 *
 * @since 2026-09-28
 */
class FlowApiTimeoutParityTest {
    private static final String API_ID = "435b4bc2-43f7-4611-988a-6a74921a43f8";

    /**
     * Empty IR config falls back to the oracle 50 s default.
     */
    @Test
    void emptyConfFallsBackToOracleDefault() {
        assertThat(FlowApiEngine.resolveTimeoutMs(Map.of())).isEqualTo(50_000L);
        assertThat(FlowApiEngine.resolveTimeoutMs(null)).isEqualTo(50_000L);
    }

    /**
     * IR {@code timeoutMs} (milliseconds) keeps the highest priority.
     */
    @Test
    void irTimeoutMsWins() {
        assertThat(FlowApiEngine.resolveTimeoutMs(irConf(120_000))).isEqualTo(120_000L);
        assertThat(FlowApiEngine.resolveTimeoutMs(irConf(120_000L))).isEqualTo(120_000L);
        assertThat(FlowApiEngine.resolveTimeoutMs(irConf("120000"))).isEqualTo(50_000L);
    }

    /**
     * Env override is seconds, like Python {@code PLUGIN_REQUEST_TIMEOUT}.
     */
    @Test
    void envSecondsOverride() {
        List<String> asked = new ArrayList<>();
        assertThat(FlowApiEngine.resolveTimeoutMs(Map.of(), key -> {
            asked.add(key);
            return "20";
        })).isEqualTo(20_000L);
        assertThat(FlowApiEngine.resolveTimeoutMs(Map.of(), key -> " 20 ")).isEqualTo(20_000L);
        assertThat(asked).containsExactly("STUDIO_DSL_API_REQUEST_TIMEOUT");
    }

    /**
     * IR wins over the env override.
     */
    @Test
    void irTimeoutMsWinsOverEnv() {
        assertThat(FlowApiEngine.resolveTimeoutMs(irConf(120_000), key -> "20")).isEqualTo(120_000L);
    }

    /**
     * Unparseable / blank env falls back to the default instead of failing.
     */
    @Test
    void invalidEnvFallsBackToDefault() {
        assertThat(FlowApiEngine.resolveTimeoutMs(Map.of(), key -> "abc")).isEqualTo(50_000L);
        assertThat(FlowApiEngine.resolveTimeoutMs(Map.of(), key -> "  ")).isEqualTo(50_000L);
        assertThat(FlowApiEngine.resolveTimeoutMs(Map.of(), key -> null)).isEqualTo(50_000L);
    }

    /**
     * IR {@code timeoutMs} reaches the HTTP client: 50 ms against a 500 ms responder times out.
     *
     * @throws Exception when the local HTTP server fails to start / stop
     */
    @Test
    void irTimeoutMsIsHonoredByHttpClient() throws Exception {
        HttpServer server = startSlowJsonServer("{\"temp\":26}", 500L);
        try {
            FlowPluginNode plugin = FlowPluginNode.fromConfigs(
                    "node_plugin", pluginConfigs(localUrl(server, "/slow"), 50L), EmptyToolRegistry.INSTANCE);
            assertThatThrownBy(
                    () -> plugin.invoke(
                            Map.of("userFields", Map.of("city", "Shenzhen")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class);
        } finally {
            server.stop(0);
        }
    }

    /**
     * Default path keeps the oracle-scale budget: a 500 ms responder succeeds without IR override.
     *
     * @throws Exception when the local HTTP server fails to start / stop
     */
    @SuppressWarnings("unchecked")
    @Test
    void slowResponseWithinDefaultSucceeds() throws Exception {
        HttpServer server = startSlowJsonServer("{\"temp\":26}", 500L);
        try {
            FlowPluginNode plugin = FlowPluginNode.fromConfigs(
                    "node_plugin", pluginConfigs(localUrl(server, "/slow"), null), EmptyToolRegistry.INSTANCE);
            Map<String, Object> out = (Map<String, Object>)
                    plugin.invoke(
                            Map.of("userFields", Map.of("city", "Shenzhen")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(out).containsKey("userFields");
        } finally {
            server.stop(0);
        }
    }

    /**
     * IR timeout in milliseconds, or null to omit the key.
     *
     * @param timeoutMs IR timeout value
     * @return configs map
     */
    private static Map<String, Object> irConf(Object timeoutMs) {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("timeoutMs", timeoutMs);
        return conf;
    }

    /**
     * Studio-like plugin configs with explicit apiId plus IR url.
     *
     * @param url HTTP url
     * @param timeoutMs IR timeout in milliseconds, or null to omit
     * @return configs
     */
    private static Map<String, Object> pluginConfigs(String url, Long timeoutMs) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("apiId", API_ID);
        configs.put("id", API_ID);
        configs.put("url", url);
        configs.put("method", "POST");
        configs.put("headers", Map.of("Content-Type", "application/json"));
        configs.put("arguments", List.of(Map.of("name", "city", "type", "string")));
        configs.put("response", List.of(Map.of("name", "temp", "type", "number")));
        if (timeoutMs != null) {
            configs.put("timeoutMs", timeoutMs);
        }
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
     * Start a JSON responder that answers after {@code delayMs}.
     *
     * @param json response body
     * @param delayMs delay before responding
     * @return server
     * @throws Exception bind failure
     */
    private static HttpServer startSlowJsonServer(String json, long delayMs) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                // server stop race: skip the remaining delay and respond immediately
            }
            respondJson(exchange, json);
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        return server;
    }

    /**
     * Write a JSON body.
     *
     * @param exchange http exchange
     * @param json response body
     * @throws java.io.IOException write failure
     */
    private static void respondJson(HttpExchange exchange, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }
}
