/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.studio.dsl.contract.EmptyToolRegistry;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * ISSUE-416 close conditions: non-2xx plugin errors keep status + path + sanitized body.
 */
class FlowApiHttpErrorDetailTest {
    @Test
    void diagnosticPath_stripsQueryUserInfoAndFragment() {
        assertThat(
                        FlowApiHttpErrorDetail.diagnosticPath(
                                "https://user:secret@api.example.com/v1/run?token=abc#frag"))
                .isEqualTo("/v1/run");
        assertThat(FlowApiHttpErrorDetail.diagnosticPath("http://127.0.0.1:9/plugins/weather"))
                .isEqualTo("/plugins/weather");
    }

    @Test
    void diagnosticPath_redactsCredentialLikeSegments() {
        assertThat(
                        FlowApiHttpErrorDetail.diagnosticPath(
                                "https://api.example.com/v1/keys/live-path-secret?q=1"))
                .isEqualTo("/v1/keys/***");
        assertThat(
                        FlowApiHttpErrorDetail.format(
                                500, "https://api.example.com/v1/keys/live-path-secret", "oops"))
                .contains("path=/v1/keys/***")
                .doesNotContain("live-path-secret");
    }

    @Test
    void sanitizeAndTruncateBody_redactsSecretsAndCapsLength() {
        String body =
                "{\"message\":\"bad field city\",\"Authorization\":\"Bearer tok-secret\","
                        + "\"access_token\":\"atk-1\",\"cookie\":\"sid=abc\"}";
        String safe = FlowApiHttpErrorDetail.sanitizeAndTruncateBody(body);
        assertThat(safe)
                .contains("bad field city")
                .doesNotContain("tok-secret")
                .doesNotContain("atk-1")
                .doesNotContain("sid=abc")
                .contains("***");

        String longBody = "x".repeat(FlowApiHttpErrorDetail.MAX_BODY_CHARS + 40);
        assertThat(FlowApiHttpErrorDetail.sanitizeAndTruncateBody(longBody))
                .hasSize(FlowApiHttpErrorDetail.MAX_BODY_CHARS + 3)
                .endsWith("...");
    }

    @Test
    void sanitizeBody_plainAuthBearer_redactsToken() {
        String safe =
                FlowApiHttpErrorDetail.sanitizeAndTruncateBody(
                        "Authorization: Bearer live-token");
        assertThat(safe)
                .isEqualTo("Authorization: ***")
                .doesNotContain("live-token")
                .doesNotContain("Bearer live");
    }

    @Test
    void format_includesStatusPathAndBody() {
        assertThat(
                        FlowApiHttpErrorDetail.format(
                                401,
                                "https://api.example.com/oauth/token?client_secret=x",
                                "{\"error\":\"invalid_client\",\"api_key\":\"leak\"}"))
                .isEqualTo(
                        "HTTP 401; path=/oauth/token; body={\"error\":\"invalid_client\",\"api_key\":\"***\"}");
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 500})
    void invokeHttp_non2xx_keepsStatusPathBody_andCauseCode(int status) throws Exception {
        String pluginBody =
                "{\"err\":\"field city invalid\",\"Authorization\":\"Bearer live-token\"}";
        HttpServer server = startErrorServer("/plugins/demo", status, pluginBody);
        try {
            String url =
                    "http://127.0.0.1:"
                            + server.getAddress().getPort()
                            + "/plugins/demo?api_key=should-not-appear";
            FlowPluginNode plugin =
                    FlowPluginNode.fromConfigs(
                            "node_plugin", pluginConfigs(url), EmptyToolRegistry.INSTANCE);
            assertThatThrownBy(
                            () ->
                                    plugin.invoke(
                                            Map.of("userFields", Map.of("city", "Shenzhen")),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .satisfies(
                            t -> {
                                if (!(t instanceof NodeExecutionException ex)) {
                                    throw new AssertionError("expected NodeExecutionException");
                                }
                                assertThat(ex.causeCode()).isEqualTo(NodeCauseCode.NODE_INVOKE_FAILED);
                                assertThat(ex.getMessage())
                                        .contains("HTTP " + status)
                                        .contains("path=/plugins/demo")
                                        .contains("field city invalid")
                                        .contains("pythonErrorCode=101745")
                                        .doesNotContain("live-token")
                                        .doesNotContain("should-not-appear")
                                        .doesNotContain("api_key=should-not-appear");
                            });
        } finally {
            server.stop(0);
        }
    }

    private static Map<String, Object> pluginConfigs(String url) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("apiId", "435b4bc2-43f7-4611-988a-6a74921a43f8");
        configs.put("url", url);
        configs.put("method", "POST");
        configs.put("arguments", List.of(Map.of("name", "city", "type", "string")));
        configs.put("response", List.of(Map.of("name", "temp", "type", "number")));
        configs.put("userFields", Map.of("inputs", List.of(), "outputs", List.of()));
        return configs;
    }

    private static HttpServer startErrorServer(String path, int status, String json) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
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
