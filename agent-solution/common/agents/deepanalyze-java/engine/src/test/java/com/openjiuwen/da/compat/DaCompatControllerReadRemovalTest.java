/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 读方消失后的行为面：sessionId 不存在不再 404（载荷即信任，任务直接受理执行）；
 * providers 探测读宿主配置面（未知 id 404，与数据面缺席无关）。
 *
 * <p>已知行为边界：SSE 客户端带
 * Accept: text/event-stream 请求 /run-stream 时，控制器错误处理器的
 * JSON Map 体无法协商（HttpMediaTypeNotAcceptableException）——503/404/400
 * 在该形态下落 500；该错误表面需 handler 面改造。本类的 503 用例经 /run
 * 非 SSE-Accept 形态验证语义。</p>
 *
 * <p>本类未承载：enrich 不再注入 settings（da.settings.*）与
 * session_memory 注入保留为 controller 内部面，需由 DaCompatControllerUnitTest
 * 补充覆盖。</p>
 *
 * @since 0.1.4
 */
@SpringBootTest(classes = DeepAnalyzeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=read-removal-test-key",
                "deepanalyze.model.backend.base_url=http://127.0.0.1:9",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false"})
public class DaCompatControllerReadRemovalTest {
    @LocalServerPort
    private int port;

    /**
     * sessionId 不存在于 sessions：受理（SSE 打开＝200），不再读方 404
     * （会话存在性校验已退役——DA /run 同源 404 语义随读方消失拆除）。
     *
     * @throws Exception HTTP 调用失败
     */
    @Test
    void runStream_nonexistentSession_acceptedNot404() throws Exception {
        HttpResponse<Void> response = postSse("{\"sessionId\":\"never-exists-session\","
                + "\"input\":\"hello\"}");
        assertThat(response.statusCode()).isEqualTo(200);
    }

    /**
     * providers 探测读宿主配置面：未知 provider id 404（不依赖数据面在场）。
     *
     * @throws Exception HTTP 调用失败
     */
    @Test
    void providerProbe_unknownHostProvider_404() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port
                        + "/api/agents/providers/unknown-p/test"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        HttpResponse<String> response = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build()
                .send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(404);
    }

    /**
     * 团队通道 gating：数据面未启用（本测试上下文 pg.enabled 缺省 false）而
     * 请求携带 teamId → 显式 503，不静默回落单 Agent。
     *
     * @throws Exception HTTP 调用失败
     */
    @Test
    void teamIdWithoutDataPlane_explicit503() throws Exception {
        HttpResponse<Void> response = postJson("/api/agents/run", "{\"sessionId\":\"team-gate-sess\","
                + "\"teamId\":\"any-team\",\"input\":\"hi\"}");
        assertThat(response.statusCode()).isEqualTo(503);
    }

    private HttpResponse<Void> postJson(final String path, final String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                .send(request, HttpResponse.BodyHandlers.discarding());
    }

    private HttpResponse<Void> postSse(final String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run-stream"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        // discarding() 的 send() 仍等流关闭——30s 请求窗需盖住 core 对死
        // 端点（127.0.0.1:9）的重试梯；core 调大重试策略时此窗需同步调
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                .send(request, HttpResponse.BodyHandlers.discarding());
    }
}
