/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.parity;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 首个脚本化 parity 场景（Phase 0 判据先行）——确定性 mock 模型驱动 DA 全装配。
 *
 * <p>场景剧本：回合1 = 调用 kb_search；回合2 = 终答 ANSWER-42。kb_search 走生产链路——按随包 OpenAPI
 * 描述文件挂载工具组服务工具，调用打到本地假工具组服务（只开 kb_search / expand）。
 * 断言全部落在<b>协议转录层</b>（mock 请求日志 + SSE 事件流），不碰被测内部
 * 状态——这是行为黄金（golden）形态：换实现不换判据。</p>
 *
 * <p>计数闸纪律：模型调用轮数 == 脚本回合数（多一轮=循环、少一轮=丢步）。</p>
 */
@SpringBootTest(classes = DeepAnalyzeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=parity-mock-key",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false"})
class DaParityScenarioE2eTest {
    private static final MockLlmServer MOCK = MockLlmServer.start(
            MockLlmServer.Turn.toolCall("kb_search", "{\"query\":\"transformer architecture\"}"),
            MockLlmServer.Turn.text("ANSWER-42"));

    /** 假工具组服务：kb_search / expand 返回带标记的结果（标记须回流到第二轮模型请求）。 */
    private static final com.sun.net.httpserver.HttpServer TOOL_PLATFORM = startToolPlatform();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void mockBackend(DynamicPropertyRegistry registry) {
        registry.add("deepanalyze.model.backend.base_url", () -> MOCK.baseUrl());
        // 列表属性整体覆盖：只声明工具组服务一项（知识服务不挂）
        String service = "deepanalyze.tool-services[0].";
        registry.add(service + "server-id", () -> "tool-platform");
        registry.add(service + "server-name", () -> "tool-platform");
        registry.add(service + "server-path", () -> "classpath:tools/openapi/tool-platform.engine.json");
        registry.add(service + "client-type", () -> "openapi-da");
        registry.add(service + "params[base_url]",
                () -> "http://127.0.0.1:" + TOOL_PLATFORM.getAddress().getPort());
        registry.add(service + "params[include_tools]", () -> "kb_search,expand");
    }

    @Test
    void scriptedScenarioRunsThroughAssemblyWithToolRoundTrip() throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run-stream"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"parity-scenario-1\",\"input\":\"请先调用 kb_search 查询 "
                                + "transformer architecture，然后给出最终回答\","
                                // 会话带知识库范围：无范围时 kb_search 等条件工具按 DA 口径对模型隐藏
                                + "\"scope\":{\"kbIds\":[\"kb-parity\"]}}"))
                .build();
        HttpResponse<java.io.InputStream> response = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);

        StringBuilder events = new StringBuilder();
        long deadline = System.currentTimeMillis() + 90_000L;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            while (System.currentTimeMillis() < deadline) {
                String line = reader.readLine();
                if (line == null) {
                    break;
                }
                events.append(line).append('\n');
                if (events.indexOf("ANSWER-42") >= 0) {
                    break;
                }
            }
        }

        assertThat(events.toString()).as("终答事件到达 SSE 流").contains("ANSWER-42");
        assertThat(MOCK.requestLog()).as("计数闸：模型调用轮数 == 脚本回合数（2）").hasSize(2);
        assertThat(MOCK.requestLog().get(0)).as("首轮请求携带工具面（kb_search 已挂载）")
                .contains("kb_search");
        assertThat(MOCK.requestLog().get(1)).as("工具结果真实回流第二轮（工具组服务返回的标记在转录里）")
                .contains("PARITY-KB-HIT");
        assertThat(MOCK.requestPaths().get(0)).as("协议路径核对：OpenAI chat/completions")
                .contains("chat/completions");

        // golden diff（Phase 0 判据收口）：结构摘要落盘/比对——缺 golden 首跑记录，
        // 有 golden 结构漂移即红；重录 -Dparity.golden.reRecord=true
        String digest = GoldenParity.structuralDigest(MOCK.requestPaths(), MOCK.requestLog());
        GoldenParity.assertMatches(java.nio.file.Path.of("src", "test", "resources", "parity-goldens"),
                "scenario-kb-search-roundtrip", digest);
    }

    private static com.sun.net.httpserver.HttpServer startToolPlatform() {
        try {
            com.sun.net.httpserver.HttpServer server =
                    com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/tools/", exchange -> {
                byte[] body = "[{\"pageId\":\"p-1\",\"title\":\"PARITY-KB-HIT\",\"score\":0.9}]"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
