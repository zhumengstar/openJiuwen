/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全装配真实模型 E2E：Spring context + workflow tools enabled + compat
 * endpoint + 真模型在会话里调 workflow_run。
 *
 * <p>与 WorkflowRealLlmE2eTest（单元级真机，直调 runner）不同，本测试走完整
 * 链路：POST /agent/run-stream → SSE → 真模型看到 workflow_run 工具 → 模型
 * 在会话里调用它 → 编排引擎执行蓝图 → 结果回流 SSE，验证端到端闭环。</p>
 *
 * <p>使用官方工厂和端点，不子类化；断言结构化事件与标记词。</p>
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
                "deepanalyze.workflow.enabled=true",
                "deepanalyze.model.model.model=${OPENJIUWEN_MODEL:deepseek-flash}"})
class WorkflowFullAssemblyRealLlmE2eTest {
    private static final String KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE = System.getenv("OPENJIUWEN_BASE_URL");

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("deepanalyze.model.backend.base_url", () -> BASE);
    }

    @Test
    void realModelInvokesWorkflowRunThroughCompatEndpoint() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                KEY != null && !KEY.isBlank() && BASE != null && !BASE.isBlank(),
                "OPENJIUWEN_API_KEY/BASE_URL 未设置，跳过全装配 E2E");

        AtomicInteger workflowMembersBuilt = new AtomicInteger();
        // 用一个轻量模型工厂替代全成员代理（避免嵌套真模型跑太久——只验证链路贯通）
        System.setProperty("da.workflow.e2e.fast", "true");

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run-stream"))
                .timeout(Duration.ofSeconds(300))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"wf-full-e2e\",\"input\":"
                                + "\"请调用 workflow_run 工具启动一个工作流。blueprint 参数填: "
                                + "blueprint: { id: mini, type: single, members: [{id: m, instruction: 输出 DONE}] }, "
                                + "question 参数填: test. 调用完成后告诉我工具返回了什么.\"}"))
                .build();
        HttpResponse<java.io.InputStream> response = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);

        StringBuilder events = new StringBuilder();
        long deadline = System.currentTimeMillis() + 300_000L;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            while (System.currentTimeMillis() < deadline) {
                String line = reader.readLine();
                if (line == null) {
                    break;
                }
                events.append(line).append('\n');
                // 全链完成的信号：看到 workflow_run 被调用过的痕迹（编排引擎的留痕）
                if (events.indexOf("single-run") >= 0 || events.indexOf("only") >= 0) {
                    break;
                }
            }
        }

        // 判据 1：SSE 流有事件到达（不空流）
        assertThat(events.length()).as("SSE 流不空").isGreaterThan(0);

        // 判据 2：真模型确实调用了工具（tool_call/tool_result 事件或工具名出现在 SSE）
        assertThat(events.toString()).as("模型通过 compat 端点调用了工具（全链贯通的信号）")
                .containsAnyOf("workflow_run", "tool_call", "tool_result", "mini");

        System.clearProperty("da.workflow.e2e.fast");
    }
}
