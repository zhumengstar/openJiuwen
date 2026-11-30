/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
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
 * H7 parity: FlowApi param locations Query / Path / Headers / Body
 * (Python {@code request_params._get_params_from_input}).
 *
 * @since 2026-09-28
 */
class FlowApiParamLocationTest {
    @Test
    void fromDict_readsMethodAndDefaultValue() {
        FlowApiParam q =
                FlowApiParam.fromDict(
                        Map.of(
                                "name", "kw",
                                "type", "string",
                                "method", "Query",
                                "required", true,
                                "default_value", "hi"));
        assertThat(q.method()).isEqualTo(FlowApiParam.METHOD_QUERY);
        assertThat(q.hasDefaultValue()).isTrue();
        assertThat(q.defaultValue()).isEqualTo("hi");
        assertThat(q.schema()).isEmpty();

        FlowApiParam bodyDefault =
                FlowApiParam.fromDict(Map.of("name", "x", "type", "string"));
        assertThat(bodyDefault.method()).isEqualTo(FlowApiParam.METHOD_BODY);
        assertThat(bodyDefault.hasDefaultValue()).isFalse();
    }

    @Test
    void nestedObject_fillsRequiredChildDefaultsFromSchema() {
        // H7 / oracle: object without top-level default still fills required children via schema.
        FlowApiParam profile =
                FlowApiParam.fromDict(
                        Map.of(
                                "name",
                                "profile",
                                "type",
                                "object",
                                "required",
                                true,
                                "schema",
                                List.of(
                                        Map.of(
                                                "name",
                                                "city",
                                                "type",
                                                "string",
                                                "required",
                                                true,
                                                "default_value",
                                                "SZ"))));
        assertThat(profile.schema()).hasSize(1);
        assertThat(profile.schema().get(0).name()).isEqualTo("city");

        Map<String, Object> inputs = new LinkedHashMap<>();
        FlowApiEngine.applyDefaultRequiredParams("api1", List.of(profile), inputs);
        assertThat(inputs).containsKey("profile");
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) inputs.get("profile");
        assertThat(nested).containsEntry("city", "SZ");
    }

    @Test
    void objectProvided_falsyFalseDefault_overwritesLikeOracle() {
        // Python: object + inputs set + default_value is False → overwrite with False.
        FlowApiParam flag =
                FlowApiParam.fromDict(
                        Map.of(
                                "name",
                                "flag",
                                "type",
                                "object",
                                "required",
                                true,
                                "default_value",
                                false));
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("flag", Map.of("kept", 1));
        FlowApiEngine.applyDefaultRequiredParams("api1", List.of(flag), inputs);
        assertThat(inputs.get("flag")).isEqualTo(false);
    }

    @Test
    void missingRequiredNonObject_noDefault_errorsWhenNotIgnored() {
        FlowApiParam name =
                FlowApiParam.fromDict(
                        Map.of("name", "name", "type", "string", "required", true));
        Map<String, Object> inputs = new LinkedHashMap<>();
        assertThatThrownBy(
                        () ->
                                FlowApiEngine.applyDefaultRequiredParams(
                                        "api1", List.of(name), inputs, false))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("param name is not support default_value");
    }

    @Test
    void missingRequiredNonObject_noDefault_ignoredLikeRestfulApi() {
        FlowApiParam name =
                FlowApiParam.fromDict(
                        Map.of("name", "name", "type", "string", "required", true));
        Map<String, Object> inputs = new LinkedHashMap<>();
        FlowApiEngine.applyDefaultRequiredParams("api1", List.of(name), inputs, true);
        assertThat(inputs).doesNotContainKey("name");
    }

    @Test
    void applyPathPlaceholders_replacesSingleBraceNames() {
        String out =
                FlowApiEngine.applyPathPlaceholders(
                        "https://api.example/users/{userId}/orders/{orderId}",
                        Map.of("userId", "u1", "orderId", "9"));
        assertThat(out).isEqualTo("https://api.example/users/u1/orders/9");
    }

    @Test
    void appendQueryString_encodesAndJoins() {
        String out =
                FlowApiEngine.appendQueryString(
                        "https://api.example/search", Map.of("kw", "a b", "page", "1"));
        assertThat(out).startsWith("https://api.example/search?");
        assertThat(out).contains("kw=a+b").contains("page=1");
    }

    @Test
    void get_putsQueryOnUrl_notBody() throws Exception {
        AtomicReference<String> capturedPath = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = startServer((path, body, headers) -> {
            capturedPath.set(path);
            capturedBody.set(body);
            return "{\"ok\":true}";
        });
        try {
            int port = server.getAddress().getPort();
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("url", "http://127.0.0.1:" + port + "/search");
            configs.put("method", "GET");
            configs.put(
                    "arguments",
                    List.of(
                            Map.of("name", "kw", "type", "string", "method", "Query"),
                            Map.of("name", "limit", "type", "integer", "method", "Query")));

            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs(
                            "api_get", configs, NodeBuildContext.defaults("wf").toolRegistry());
            ComponentExecutable exec = plugin;
            exec.invoke(
                    Map.of("userFields", Map.of("kw", "hello", "limit", 10)),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

            assertThat(capturedPath.get()).contains("/search?").contains("kw=hello").contains("limit=10");
            assertThat(capturedBody.get()).isNullOrEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void post_splitsPathQueryHeadersBody() throws Exception {
        AtomicReference<String> capturedPath = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        AtomicReference<Map<String, List<String>>> capturedHeaders = new AtomicReference<>();
        HttpServer server = startServer((path, body, headers) -> {
            capturedPath.set(path);
            capturedBody.set(body);
            capturedHeaders.set(headers);
            return "{\"ok\":true}";
        });
        try {
            int port = server.getAddress().getPort();
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("url", "http://127.0.0.1:" + port + "/users/{userId}");
            configs.put("method", "POST");
            configs.put(
                    "arguments",
                    List.of(
                            Map.of("name", "userId", "type", "string", "method", "Path"),
                            Map.of("name", "trace", "type", "string", "method", "Query"),
                            Map.of("name", "X-Token", "type", "string", "method", "Headers"),
                            Map.of("name", "city", "type", "string", "method", "Body")));

            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs(
                            "api_post", configs, NodeBuildContext.defaults("wf").toolRegistry());
            plugin.invoke(
                    Map.of(
                            "userFields",
                            Map.of(
                                    "userId", "42",
                                    "trace", "t1",
                                    "X-Token", "secret",
                                    "city", "SZ")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

            assertThat(capturedPath.get()).startsWith("/users/42?").contains("trace=t1");
            assertThat(capturedPath.get()).doesNotContain("{userId}");
            assertThat(capturedBody.get()).contains("\"city\"").contains("SZ");
            assertThat(capturedBody.get()).doesNotContain("userId").doesNotContain("trace").doesNotContain("X-Token");
            assertThat(firstHeader(capturedHeaders.get(), "X-Token")).contains("secret");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requiredMissing_fillsDefaultValueIntoQuery() throws Exception {
        AtomicReference<String> capturedPath = new AtomicReference<>();
        HttpServer server = startServer((path, body, headers) -> {
            capturedPath.set(path);
            return "{\"ok\":true}";
        });
        try {
            int port = server.getAddress().getPort();
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put("url", "http://127.0.0.1:" + port + "/q");
            configs.put("method", "GET");
            configs.put(
                    "arguments",
                    List.of(
                            Map.of(
                                    "name", "kw",
                                    "type", "string",
                                    "method", "Query",
                                    "required", true,
                                    "default_value", "fallback")));

            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs(
                            "api_def", configs, NodeBuildContext.defaults("wf").toolRegistry());
            plugin.invoke(
                    Map.of("userFields", Map.of()),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

            assertThat(capturedPath.get()).contains("kw=fallback");
        } finally {
            server.stop(0);
        }
    }

    /**
     * Minimal HTTP exchange handler for in-process test server.
     */
    @FunctionalInterface
    private interface Handler {
        /**
         * Handle one request.
         *
         * @param path request path with query
         * @param body request body
         * @param headers request headers
         * @return response body
         * @throws IOException on I/O failure
         */
        String handle(String path, String body, Map<String, List<String>> headers) throws IOException;
    }

    private static HttpServer startServer(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = exchange.getRequestBody()) {
                in.transferTo(buf);
            }
            String reqBody = buf.toString(StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            if (query != null && !query.isBlank()) {
                path = path + "?" + query;
            }
            String resp;
            try {
                resp = handler.handle(path, reqBody, Map.copyOf(exchange.getRequestHeaders()));
            } catch (IOException | IllegalStateException | IllegalArgumentException e) {
                resp = "{\"error\":\"" + e.getMessage() + "\"}";
                exchange.sendResponseHeaders(500, resp.getBytes(StandardCharsets.UTF_8).length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp.getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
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

    private static java.util.Optional<String> firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) {
            return java.util.Optional.empty();
        }
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() != null
                    && e.getKey().equalsIgnoreCase(name)
                    && e.getValue() != null
                    && !e.getValue().isEmpty()) {
                return java.util.Optional.of(e.getValue().get(0));
            }
        }
        return java.util.Optional.empty();
    }
}
