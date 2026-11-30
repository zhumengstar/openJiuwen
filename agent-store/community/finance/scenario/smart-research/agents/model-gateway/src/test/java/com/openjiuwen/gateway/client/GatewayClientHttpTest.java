/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient;
import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.TokenRecorder;
import com.openjiuwen.gateway.config.TokenRecorder.TokenFailure;
import com.openjiuwen.gateway.config.TokenRecorder.TokenUsage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M2 client 域单测：内嵌 HttpServer 模拟上游（/chat/completions 同步+SSE 流式），
 * 覆盖 LlmGatewayClient 记账维度（role/routeKey=proxy/provider）、失败分类落账、
 * ModelValidator 连通测试、ProxyModelClientFactory 下发模式 invoke。
 */
class GatewayClientHttpTest {
    static HttpServer server;
    static String base;
    static final List<Call> calls = new CopyOnWriteArrayList<>();

    static final TokenRecorder RECORDER = new TokenRecorder() {
        @Override
        public void record(TokenUsage usage) {
            calls.add(new Call(usage.agentId(), usage.role(), usage.model(), usage.routeKey(), usage.provider(),
                    usage.inputTokens(), usage.outputTokens(), usage.totalTokens(), "success", null));
        }

        @Override
        public void recordFailure(TokenFailure failure) {
            calls.add(new Call(failure.agentId(), failure.role(), failure.model(), failure.routeKey(),
                    failure.provider(), 0, 0, 0, "failed", failure.errorType()));
        }
    };

    static final CredentialDecrypter DECRYPTER = enc -> "plain-key-" + enc;

    /** 记账捕获器。 */
    record Call(String agentId, String role, String model, String routeKey, String provider,
                int in, int out, int total, String status, String errorType) {}
    static ModelConfigEntity model(String provider) {
        ModelConfigEntity m = new ModelConfigEntity();
        m.setId("m_test");
        m.setName("测试模型");
        m.setProvider(provider);
        m.setModel("test-model");
        m.setApiBase("");  // 每用例前 setBase 设置
        m.setApiKeyEncrypted("enc-abc");
        m.setStatus("active");
        return m;
    }

    @BeforeAll
    static void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 同步上游：回 OpenAI 格式 content+usage
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("\"model\":\"boom\"")) {
                respond(exchange, 429, "{\"error\":\"rate limited\"}");
                return;
            }
            if (body.contains("\"messages\":\"corrupt\"")) {
                respond(exchange, 200, "not-json");
                return;
            }
            respond(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"hi\"}}],"
                    + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5,\"total_tokens\":8}}");
        });
        // 流式上游：SSE 逐 delta + 末帧 usage + [DONE]（apiBase=/stream，最终 URL=/stream/chat/completions）
        server.createContext("/stream/chat/completions", exchange -> {
            byte[] body = ("data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n"
                    + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":2,"
                    + "\"total_tokens\":4}}\n"
                    + "data: [DONE]\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        // 测试校验端点（apiBase=/test，最终 URL=/test/chat/completions）
        server.createContext("/test/chat/completions", exchange ->
                respond(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}"));
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, b.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(b);
        }
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Test
    void chatParsesContentUsageAndRecordsProxyDimensions() {
        ModelConfigEntity m = model("openai");
        m.setApiBase(base + "/v1");
        LlmGatewayClient.LlmGatewayException[] err = new LlmGatewayClient.LlmGatewayException[1];
        LlmGatewayClient.ChatResult r = null;
        try {
            r = new LlmGatewayClient(RECORDER, DECRYPTER)
                    .chat(m, List.of(Map.of("role", "user", "content", "ping")), LlmParams.ofTemperature(0.1),
                            new LlmGatewayClient.CallContext(null, "agent-a", "credit_analyst"));
        } catch (LlmGatewayClient.LlmGatewayException e) {
            err[0] = e;
        }
        assertEquals(null, err[0]);
        assertEquals("hi", r.content());
        assertEquals("test-model", r.model());
        assertEquals(8, r.totalTokens());
        Call c = calls.get(calls.size() - 1);
        assertEquals("agent-a", c.agentId());
        assertEquals("credit_analyst", c.role());
        assertEquals(LlmGatewayClient.ROUTE_KEY_PROXY, c.routeKey());
        assertEquals("openai", c.provider());
        assertEquals(3, c.in());
        assertEquals(5, c.out());
        assertEquals(8, c.total());
        assertEquals("success", c.status());
    }

    @Test
    void chatNon200RecordsFailureWithStatusClassAndThrows() {
        ModelConfigEntity m = model("openai");
        m.setApiBase(base + "/v1");
        m.setModel("boom");  // 触发 mock 上游 429
        assertThrows(LlmGatewayClient.LlmGatewayException.class, () -> new LlmGatewayClient(RECORDER, DECRYPTER)
                .chat(m, List.of(Map.of("role", "user", "content", "x")), LlmParams.ofTemperature(0.1),
                        new LlmGatewayClient.CallContext(null, "agent-a", "role-x")));
        Call c = calls.get(calls.size() - 1);
        assertEquals("failed", c.status());
        assertEquals("429", c.errorType());
    }

    @Test
    void chatBadJsonRecordsOtherFailure() {
        ModelConfigEntity m = model("openai");
        m.setApiBase(base + "/v1");
        m.setModel("corrupt-placeholder");
        // mock 端以 messages 含 "corrupt" 触发非 JSON 响应
        assertThrows(LlmGatewayClient.LlmGatewayException.class, () -> new LlmGatewayClient(RECORDER, DECRYPTER)
                .chat(m, "corrupt", LlmParams.ofTemperature(0.1), new LlmGatewayClient.CallContext(null, "agent-a",
                        "role-x")));
        Call c = calls.get(calls.size() - 1);
        assertEquals("failed", c.status());
        assertEquals("other", c.errorType());
    }

    @Test
    void chatStreamRelaysTokensRecordsUsageAndSignalsDone() {
        ModelConfigEntity m = model("zhipu");
        m.setApiBase(base + "/stream");
        List<String> tokens = new CopyOnWriteArrayList<>();
        AtomicReference<String> doneModel = new AtomicReference<>();
        AtomicReference<Integer> doneTotal = new AtomicReference<>();
        new LlmGatewayClient(RECORDER, DECRYPTER).chatStream(m, List.of(Map.of("role", "user", "content", "写")),
                LlmParams.ofTemperature(0.1),
                new LlmGatewayClient.CallContext(null, "agent-b", "writer"),
                new LlmGatewayClient.StreamListener() {
                    @Override
                    public void onToken(String token) {
                        tokens.add(token);
                    }
                    @Override
                    public void onDone(String mdl, int totalTokens) {
                        doneModel.set(mdl);
                        doneTotal.set(totalTokens);
                    }
                    @Override
                    public void onError(String message) {
                        throw new AssertionError("不应 onError: " + message);
                    }
                });
        assertEquals(List.of("你", "好"), tokens);
        assertEquals("test-model", doneModel.get());
        assertEquals(4, doneTotal.get());
        Call c = calls.get(calls.size() - 1);
        assertEquals("agent-b", c.agentId());
        assertEquals("writer", c.role());
        assertEquals(LlmGatewayClient.ROUTE_KEY_PROXY, c.routeKey());
        assertEquals("zhipu", c.provider());
        assertEquals(4, c.total());
    }

    @Test
    void chatStreamUpstreamErrorSignalsOnError() {
        ModelConfigEntity m = model("openai");
        m.setApiBase(base + "/v1");
        m.setModel("boom");
        AtomicReference<String> error = new AtomicReference<>();
        new LlmGatewayClient(RECORDER, DECRYPTER).chatStream(m, List.of(Map.of("role", "user", "content", "x")),
                LlmParams.ofTemperature(0.1),
                new LlmGatewayClient.CallContext(null, "agent-b", "writer"),
                new LlmGatewayClient.StreamListener() {
                    @Override
                    public void onToken(String token) { }
                    @Override
                    public void onDone(String mdl, int totalTokens) {
                        throw new AssertionError("不应 onDone");
                    }
                    @Override
                    public void onError(String message) {
                        error.set(message);
                    }
                });
        assertTrue(error.get().contains("上游 HTTP 429"));
        assertEquals("429", calls.get(calls.size() - 1).errorType());
    }

    @Test
    void validatorReturnsReplyOnHealthyModel() throws Exception {
        ModelConfigEntity m = model("openai");
        m.setApiBase(base + "/test");
        String reply = new ModelValidator(DECRYPTER).testChat(m, "在吗");
        assertEquals("OK", reply);
    }

    @Test
    void proxyModelClientInvokeForwardsToLeadProxy() throws Exception {
        // 模拟 lead 代理：/api/llm/chat 回代理格式 {content, usage}
        server.createContext("/api/llm/chat", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(body.contains("\"agentId\":\"dd_agent\""));
            assertTrue(body.contains("\"modelId\":\"m9\""));
            respond(exchange, 200, "{\"content\":\"代理回复\",\"usage\":{\"prompt\":7,\"completion\":9,\"total\":16}}");
        });
        Model.ModelClientFactory f = new ProxyModelClientFactory(base, "dd_agent", "dd_analyst", "m9");
        assertEquals(ProxyModelClientFactory.PROVIDER, f.providerName());
        BaseModelClient client = f.create(ModelRequestConfig.builder().modelName("any").build(),
                ModelClientConfig.builder().clientProvider(ProxyModelClientFactory.PROVIDER).clientId("dd_agent")
                        .apiKey("proxy-no-key").apiBase(base).build());
        AssistantMessage msg = client.invoke(
                List.of(new com.openjiuwen.core.foundation.llm.schema.UserMessage("你好")), null, 0.1f, null,
                null, null, null, null, null, Map.of());
        assertEquals("代理回复", msg.getContent());
        assertEquals(16, msg.getUsageMetadata().getTotalTokens());
    }
}
