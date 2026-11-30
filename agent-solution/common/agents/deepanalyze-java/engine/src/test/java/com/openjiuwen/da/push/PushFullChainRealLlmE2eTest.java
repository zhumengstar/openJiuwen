/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.push;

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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 推送族全链真模型 E2E——本批新能力（会话工作区＋推送通道＋SSE 事件）的
 * 端到端判据：POST /api/agents/run-stream → 真模型调用 push_content →
 * SSE 流含工具调用与推送事件 → 会话目录 .push/history.jsonl 落盘。
 *
 * <p>与桩级通道测试（DaPushChannelTest）互补：桩测契约三态与去重身份，
 * 本测验证装配面（工具上架/通道绑定/翻译泵）在真模型回路里的贯通。</p>
 *
 * <p>Env：{@code OPENJIUWEN_API_KEY} + {@code OPENJIUWEN_BASE_URL}（缺任一跳过）。</p>
 */
@SpringBootTest(classes = DeepAnalyzeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=${OPENJIUWEN_API_KEY:ci-dummy-key}",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.model.model.model=${OPENJIUWEN_MODEL:deepseek-flash}"})
class PushFullChainRealLlmE2eTest {
    private static final String KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE = System.getenv("OPENJIUWEN_BASE_URL");

    /** 会话工作区基础根（静态临时目录——断言会话段落盘位置）。 */
    private static final Path WORKSPACE_ROOT;

    static {
        try {
            WORKSPACE_ROOT = Files.createTempDirectory("da-push-e2e-ws");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("deepanalyze.model.backend.base_url", () -> BASE);
        registry.add("deepanalyze.workspace.root", () -> WORKSPACE_ROOT.toString());
    }

    /**
     * 已知限制：core 0.1.17 异步线程池下 ThreadLocal 跨线程不可见。
     * 跨线程会话可达需经 ToolCallInputs 属性注入或 core 上下文传播。
     * AtomicReference 单槽兜底在多会话并发下存在确定性竞态，不能作为恢复方案。
     * 测试保留代码但暂时禁用，恢复时需同时移除 @Disabled。
     *
     * @throws Exception 模型调用或推送链路断言失败
     */
    @Test
    @org.junit.jupiter.api.Disabled("跨线程会话可达尚未实现，AtomicReference 单槽方案存在并发竞态")
    void realModelPushesContentThroughFullChain() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                KEY != null && !KEY.isBlank() && BASE != null && !BASE.isBlank(),
                "OPENJIUWEN_API_KEY/BASE_URL 未设置，跳过推送全链真模型 E2E");

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run-stream"))
                .timeout(Duration.ofSeconds(180))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"push-e2e-s1\",\"input\":"
                                + "\"请立即调用 push_content 工具，参数固定为: type=text, "
                                + "title=推送链路验证, data=full-chain-marker-20261010。"
                                + "调用完成后只回复 done。\"}"))
                .build();
        HttpResponse<java.io.InputStream> response = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);

        StringBuilder events = new StringBuilder();
        long deadline = System.currentTimeMillis() + 180_000L;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            while (System.currentTimeMillis() < deadline) {
                String line = reader.readLine();
                if (line == null) {
                    break;
                }
                events.append(line).append('\n');
            }
        }

        // 链路判据一：模型确实发起了 push_content 工具调用
        assertThat(events.toString()).as("SSE 流含 push_content 工具调用").contains("push_content");
        // 链路判据二：工具结果推送成功（三态中的成功态；wire 上结果 JSON 经 SSE data 转义）
        assertThat(events.toString()).as("工具结果为推送成功").contains("pushed\\\":true");
        // 链路判据三：SSE 推送事件（翻译泵产出，前端卡片数据源）
        assertThat(events.toString()).as("SSE 含 push_content 事件帧").contains("event: push_content");
        // 链路判据三之二：结果附带推送历史（成功态附加契约）
        assertThat(events.toString()).as("结果含 pushedHistory 附加").contains("totalPushed");

        // 链路判据四：会话工作区落盘——历史仓在 {基础根}/{会话段}/.push/ 下
        Path history = WORKSPACE_ROOT.resolve("push-e2e-s1").resolve(".push").resolve("history.jsonl");
        assertThat(history).as("推送历史落盘到会话段保留区").isRegularFile();
        assertThat(Files.readString(history, StandardCharsets.UTF_8))
                .as("历史行含推送标题与完整哈希")
                .contains("推送链路验证").contains("\"hash\"");
    }
}
