/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FEAT-031 ISSUE I: IR {@code configs.headers} must appear on outbound HTTP.
 *
 * @since 0.1.1
 */
class FlowApiInlineHeadersTest {
    @Test
    void invokeSendsInlineConfigHeaders() throws Exception {
        AtomicReference<Map<String, List<String>>> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/plugin/weather", exchange -> {
            captured.set(Map.copyOf(exchange.getRequestHeaders()));
            byte[] body = "{\"temp\":26}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/plugin/weather";
            Map<String, Object> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/json");
            headers.put("X-Contract", "plugin-canary");
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("url", url);
            configs.put("method", "POST");
            configs.put("headers", headers);
            configs.put("arguments", List.of(Map.of("name", "city", "type", "string")));
            configs.put(
                    "response",
                    List.of(Map.of("name", "temp", "type", "number")));

            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs("node_plugin", configs, NodeBuildContext.defaults("wf").toolRegistry());
            assertThat(plugin.configs().get("headers")).isEqualTo(headers);

            ComponentExecutable exec = plugin;
            exec.invoke(
                    Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

            Map<String, List<String>> reqHeaders = captured.get();
            assertThat(reqHeaders).isNotNull();
            assertThat(firstHeader(reqHeaders, "X-Contract")).contains("plugin-canary");
            assertThat(firstHeader(reqHeaders, "Content-Type"))
                    .hasValueSatisfying(v -> assertThat(v).contains("application/json"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sessionRuntimeAuthHeadersOverrideInlineSameName() throws Exception {
        AtomicReference<Map<String, List<String>>> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/echo", exchange -> {
            captured.set(Map.copyOf(exchange.getRequestHeaders()));
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/echo";
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("url", url);
            configs.put("method", "POST");
            configs.put("headers", Map.of("X-Contract", "from-ir"));

            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs("node_plugin", configs, NodeBuildContext.defaults("wf").toolRegistry());

            NodeSessionApi session = mock(NodeSessionApi.class);
            when(session.getGlobalState(eq("runtime_auth_headers")))
                    .thenReturn(Map.of("default", Map.of("X-Contract", "from-session")));

            plugin.invoke(Map.of("userFields", Map.of()), session, null);

            assertThat(firstHeader(captured.get(), "X-Contract")).contains("from-session");
        } finally {
            server.stop(0);
        }
    }

    private static Optional<String> firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) {
            return Optional.empty();
        }
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase(name)) {
                continue;
            }
            List<String> values = e.getValue();
            if (values != null && !values.isEmpty()) {
                return Optional.of(values.get(0));
            }
        }
        return Optional.empty();
    }
}
