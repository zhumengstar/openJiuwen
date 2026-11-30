/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * 重放属主绑定强制模式 E2E（deepanalyze.compat.require-session-binding=true，安全默认）：
 * 未携带 sessionId 的重放一律 404，携带匹配 sessionId 放行。
 *
 * @since 0.1.1
 */
@SpringBootTest(classes = {DeepAnalyzeApplication.class,
        DaCompatSessionBindingE2ETest.QuickExecutorConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=e2e-test-key",
                "deepanalyze.model.backend.base_url=http://127.0.0.1:9",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.compat.require-session-binding=true"})
class DaCompatSessionBindingE2ETest {
    @LocalServerPort
    private int port;

    @Test
    void reconnect_withoutSessionId_rejected404() throws Exception {
        // Given：任务已创建并跑完
        String taskId = runQuickTask("sess-alpha");
        // When：不携带 sessionId 重放
        HttpResponse<String> response = getStream(taskId, null);
        // Then：强制模式下 404 通用错误体
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("Task not found or buffer expired");
    }

    @Test
    void reconnect_withMatchingSessionId_allowed() throws Exception {
        // Given
        String taskId = runQuickTask("sess-beta");
        // When / Then：匹配放行、不匹配拒绝
        assertThat(getStream(taskId, "sess-beta").statusCode()).isEqualTo(200);
        assertThat(getStream(taskId, "sess-gamma").statusCode()).isEqualTo(404);
    }

    @Test
    void controlPlane_strictMode_requiresSessionBinding() throws Exception {
        // Given：任务已跑完（注册表有记录）
        String taskId = runQuickTask("sess-delta");
        // When / Then：status 未携带/错误 sessionId 均 404，匹配放行
        assertThat(getWithSession("/api/agents/status/" + taskId, null).statusCode()).isEqualTo(404);
        assertThat(getWithSession("/api/agents/status/" + taskId, "sess-other").statusCode()).isEqualTo(404);
        assertThat(getWithSession("/api/agents/status/" + taskId, "sess-delta").statusCode()).isEqualTo(200);
        // When / Then：tasks 异属主谓词过滤为空数组（DA 读侧同源），匹配返回记录
        assertThat(getWithSession("/api/agents/tasks/sess-delta", "sess-other").body()).isEqualTo("[]");
        assertThat(getWithSession("/api/agents/tasks/sess-delta", "sess-delta").body()).contains(taskId);
        // When / Then：cancel/answer/inject 未携带 sessionId 均拒绝（404 通用体）
        assertThat(postWithSession("/api/agents/cancel/" + taskId, "{}", null).statusCode()).isEqualTo(404);
        assertThat(postWithSession("/api/agents/answer/" + taskId, "{\"answer\":\"x\"}", null).statusCode())
                .isEqualTo(404);
        assertThat(postWithSession("/api/agents/inject/" + taskId, "{\"message\":\"x\"}", null).statusCode())
                .isEqualTo(404);
    }

    private HttpResponse<String> getWithSession(String path, String sessionId) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10)).GET();
        if (sessionId != null) {
            builder.header("X-Da-Session-Id", sessionId);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> postWithSession(String path, String json, String sessionId) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (sessionId != null) {
            builder.header("X-Da-Session-Id", sessionId);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String runQuickTask(String sessionId) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run-stream"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"" + sessionId + "\",\"input\":\"script:quick\"}"))
                .build();
        HttpResponse<java.io.InputStream> response =
                client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        String body = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
        String idLine = body.lines().filter(line -> line.startsWith("id: ")).findFirst().orElseThrow();
        return idLine.substring(4, idLine.lastIndexOf('-'));
    }

    private HttpResponse<String> getStream(String taskId, String sessionId) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/stream/" + taskId))
                .timeout(Duration.ofSeconds(10)).GET();
        if (sessionId != null) {
            builder.header("X-Da-Session-Id", sessionId);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 快速脚本执行器：立即发 answer 收尾。 */
    @TestConfiguration
    static class QuickExecutorConfig {
        @Bean
        DaTaskExecutor quickDaTaskExecutor() {
            return (DaTaskExecution execution) -> {
                pushAll(execution.translator().onChunk(answerChunk()), execution);
                pushAll(execution.translator().onStreamClosed(), execution);
                DaHandlerTaskExecutor.settle(execution);
            };
        }

        private static com.openjiuwen.service.spec.dto.QueryChunk answerChunk() {
            java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("type", "answer");
            data.put("index", 0);
            data.put("payload", java.util.Map.of("output", "done"));
            return new com.openjiuwen.service.spec.dto.QueryChunk(
                    com.openjiuwen.service.spec.dto.QueryChunk.TYPE_CHUNK, data);
        }

        private static void pushAll(List<DaEvent> events, DaTaskExecution execution) {
            for (DaEvent event : events) {
                execution.buffer().push(execution.taskId(), event.event(), event.data());
            }
        }
    }
}
