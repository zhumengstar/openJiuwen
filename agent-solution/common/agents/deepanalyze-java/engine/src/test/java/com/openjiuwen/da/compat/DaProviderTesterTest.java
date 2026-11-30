/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * DaProviderTester 单测：内嵌 HTTP 桩承载 /models、/chat/completions、/messages
 * 三种探测路径（DA 同源策略）。
 *
 * @since 0.1.1
 */
class DaProviderTesterTest {
    private HttpServer stubServer;

    private final DaProviderTester tester = new DaProviderTester();

    @AfterEach
    void tearDown() {
        if (stubServer != null) {
            stubServer.stop(0);
        }
    }

    @Test
    void test_modelsEndpointListsModel_successWithoutWarning() throws Exception {
        // Given：/models 返回含目标模型
        Map<String, StubAnswer> routes = Map.of("/models", new StubAnswer(200, "{\"data\":[{\"id\":\"glm-5\"}]}"));
        spinUpStub(routes);
        // When
        Map<String, Object> result = tester.test(providerUnderTest("openai-compatible", "glm-5"));
        // Then
        assertThat(result.get("success")).isEqualTo(true);
        assertThat(result.get("models")).isEqualTo(List.of("glm-5"));
        assertThat(result.containsKey("warning")).isFalse();
    }

    @Test
    void test_modelMissingFromList_successWithWarning() throws Exception {
        // Given：/models 可达但不含目标模型
        spinUpStub(Map.of("/models", new StubAnswer(200, "{\"data\":[{\"id\":\"other\"}]}")));
        // When
        Map<String, Object> result = tester.test(providerUnderTest("openai-compatible", "glm-5"));
        // Then：保持成功但附 warning（与 DA 对缺失目标模型的处理一致）
        assertThat(result.get("success")).isEqualTo(true);
        assertThat(String.valueOf(result.get("warning"))).contains("glm-5");
    }

    @Test
    void test_modelsUnreachable_fallsBackToChatCompletions() throws Exception {
        // Given：/models 404，/chat/completions 200
        spinUpStub(Map.of("/models", new StubAnswer(404, "not found"),
                "/chat/completions", new StubAnswer(200, "{\"choices\":[]}")));
        // When
        Map<String, Object> result = tester.test(providerUnderTest("openai-compatible", "glm-5"));
        // Then
        assertThat(result.get("success")).isEqualTo(true);
        assertThat(result.get("models")).isEqualTo(List.of("glm-5"));
    }

    @Test
    void test_chatReturnsEmbeddedError_failure() throws Exception {
        // Given：HTTP 200 但响应体携带错误
        spinUpStub(Map.of("/models", new StubAnswer(404, "not found"),
                "/chat/completions", new StubAnswer(200, "{\"error\":\"model not found\"}")));
        // When
        Map<String, Object> result = tester.test(providerUnderTest("openai-compatible", "bad-model"));
        // Then
        assertThat(result.get("success")).isEqualTo(false);
        assertThat(String.valueOf(result.get("error"))).contains("model not found");
    }

    @Test
    void test_anthropicCompatible_probesMessagesEndpoint() throws Exception {
        // Given：/messages 200
        spinUpStub(Map.of("/messages", new StubAnswer(200, "{\"id\":\"msg-1\"}")));
        // When
        Map<String, Object> result = tester.test(providerUnderTest("anthropic-compatible", "claude-x"));
        // Then
        assertThat(result.get("success")).isEqualTo(true);
        assertThat(result.get("models")).isEqualTo(List.of("claude-x"));
    }

    @Test
    void test_connectionRefused_failureWithoutStatus() {
        // Given：端口不可达（9 端口 Discard 协议位，本机无监听）
        DaProviderConfig provider = new DaProviderConfig("p1", "X", "openai-compatible",
                "http://127.0.0.1:9", "k", "m");
        // When
        Map<String, Object> result = tester.test(provider);
        // Then
        assertThat(result.get("success")).isEqualTo(false);
        assertThat(result.containsKey("status")).isFalse();
    }

    private DaProviderConfig providerUnderTest(String type, String model) {
        int port = stubServer.getAddress().getPort();
        return new DaProviderConfig("p1", "Test", type, "http://127.0.0.1:" + port, "test-key", model);
    }

    private void spinUpStub(Map<String, StubAnswer> routes) throws IOException {
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/", exchange -> {
            StubAnswer answer = routes.getOrDefault(exchange.getRequestURI().getPath(),
                    new StubAnswer(404, "not found"));
            byte[] payload = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(answer.status(), payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        stubServer.start();
    }

    /**
     * 桩应答（路径到状态码与响应体的映射条目）。
     *
     * @param status HTTP 状态码
     * @param body 响应体
     * @since 0.1.1
     */
    private record StubAnswer(int status, String body) {
    }
}
