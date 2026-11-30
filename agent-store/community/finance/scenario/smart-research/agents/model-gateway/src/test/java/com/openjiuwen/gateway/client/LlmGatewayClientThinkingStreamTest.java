/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.TokenRecorder;
import com.openjiuwen.gateway.config.TokenRecorder.TokenFailure;
import com.openjiuwen.gateway.config.TokenRecorder.TokenUsage;
import com.openjiuwen.gateway.route.CredentialDecrypter;
import com.openjiuwen.gateway.route.LlmParams;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批1 SSE 顺序测试：内嵌 HttpServer 模拟 deepseek 上游（reasoning_content 与 content 帧交错），
 * 锁定 onThinking/onToken 回调顺序与内容 + 思考请求 payload 翻译正确性（快照矩阵之外的
 * HTTP 集成层验证）。
 */
class LlmGatewayClientThinkingStreamTest {
    static HttpServer server;
    static String base;

    static final List<String> events = new ArrayList<>();
    static final List<String> requestBodies = new ArrayList<>();

    static final TokenRecorder RECORDER = new TokenRecorder() {
        @Override
        public void record(TokenUsage usage) { }
        @Override
        public void recordFailure(TokenFailure failure) { }
    };

    static final CredentialDecrypter DECRYPTER = enc -> "plain-key";

    static ModelConfigEntity model(String provider) {
        ModelConfigEntity m = new ModelConfigEntity();
        m.setId("m_test");
        m.setName("测试模型");
        m.setProvider(provider);
        m.setModel("demo-model");
        m.setApiBase("");
        m.setApiKeyEncrypted("enc");
        m.setStatus("active");
        return m;
    }

    @BeforeAll
    static void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            requestBodies.add(new String(reqBytes, StandardCharsets.UTF_8));
            String body = new String(reqBytes, StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            boolean isStream = body.contains("\"stream\":true") || body.contains("\"stream\": true");
            if (!isStream) {
                // 同步响应：content + reasoning_content + usage
                String resp = "{\"choices\":[{\"message\":{\"content\":\"最终答案\","
                        + "\"reasoning_content\":\"让我想一想\"}}],"
                        + "\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":22,\"total_tokens\":33}}";
                byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
                return;
            }
            // SSE：reasoning 帧 → content 帧交错（帧序即回调序）
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(frame("思考A"));
                os.write(frame("思考B"));
                os.write(bytes("data: {\"choices\":[{\"delta\":{\"content\":\"正文1\"}}]}\n\n"));
                os.write(bytes("data: {\"choices\":[{\"delta\":{\"content\":\"正文2\"}}]}\n\n"));
                os.write(bytes("data: {\"choices\":[{\"delta\":{}}],\"usage\":{\"total_tokens\":42}}\n\n"));
                os.write(bytes("data: [DONE]\n\n"));
                os.flush();
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    /**
     * SSE data 帧助手：reasoning_content 帧（data: 前缀 + 帧尾空行）。 
     *
     * @param reasoning 推理。
     * @return 返回处理结果。
     */
    private static byte[] frame(String reasoning) {
        return ("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"" + reasoning + "\"}}]}\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * SSE data 帧助手：任意字符串 → UTF-8 字节。 
     *
     * @param s 参数 s。
     * @return 返回字节的结果。
     */
    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Test
    void streamOrderReasoningThenContent() {
        events.clear();
        LlmGatewayClient client = new LlmGatewayClient(RECORDER, DECRYPTER);
        ModelConfigEntity m = model("deepseek");
        m.setApiBase(base);
        LlmParams params = new LlmParams(0.6, null, null, "on", "high", null, null);
        client.chatStream(m, List.of(Map.of("role", "user", "content", "hi")), params,
                new LlmGatewayClient.CallContext(null, "agent-1", "writer"),
                new LlmGatewayClient.StreamListener() {
                    @Override
                    public void onThinking(String delta) {
                        events.add("think:" + delta);
                    }
                    @Override
                    public void onToken(String token) {
                        events.add("token:" + token);
                    }
                    @Override
                    public void onDone(String mdl, int total) {
                        events.add("done:" + total);
                    }
                    @Override
                    public void onError(String msg) {
                        events.add("error:" + msg);
                    }
                });
        assertEquals(List.of("think:思考A", "think:思考B", "token:正文1", "token:正文2", "done:42"), events);
    }

    @Test
    void syncChatCarriesReasoning() {
        LlmGatewayClient client = new LlmGatewayClient(RECORDER, DECRYPTER);
        ModelConfigEntity m = model("deepseek");
        m.setApiBase(base);
        LlmGatewayClient.ChatResult r = client.chat(m, List.of(Map.of("role", "user", "content", "hi")),
                LlmParams.ofTemperature(0.5), new LlmGatewayClient.CallContext(null, "agent-1", "writer"));
        assertEquals("最终答案", r.content());
        assertEquals("让我想一想", r.reasoningContent());
    }

    @Test
    void thinkingPayloadTranslatedForDeepseek() {
        requestBodies.clear();
        LlmGatewayClient client = new LlmGatewayClient(RECORDER, DECRYPTER);
        ModelConfigEntity m = model("deepseek");
        m.setApiBase(base);
        client.chat(m, List.of(Map.of("role", "user", "content", "hi")),
                new LlmParams(0.6, null, null, "on", "high", null, null),
                new LlmGatewayClient.CallContext(null, "agent-1", "writer"));
        String body = String.join("", requestBodies);
        assertTrue(body.contains("\"thinking\":{\"type\":\"enabled\"}"));
        assertTrue(body.contains("\"reasoning_effort\":\"high\""));
        assertTrue(body.contains("\"temperature\":0.6"));
    }
}
