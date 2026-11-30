/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.DeepAnalyzeApplication;
import com.openjiuwen.service.spec.dto.QueryChunk;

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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 服务间认证过滤器 E2E：启用后无合法密钥的请求一律 401
 * （不区分缺失与不匹配），合法密钥放行；探活端点不在守护范围。
 *
 * @since 0.1.1
 */
@SpringBootTest(classes = {DeepAnalyzeApplication.class, DaServiceAuthE2ETest.QuickExecutorConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=e2e-test-key",
                "deepanalyze.model.backend.base_url=http://127.0.0.1:9",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.auth.enabled=true",
                "deepanalyze.auth.engine-secret=e2e-shared-secret"})
class DaServiceAuthE2ETest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @LocalServerPort
    private int port;

    @Test
    void agentEndpoints_withoutSecret_rejected401() throws Exception {
        // Given / When：无密钥访问控制面与流式面
        HttpResponse<String> status = get("/api/agents/status/any-task", null);
        HttpResponse<String> stream = get("/api/agents/stream/any-task", null);
        // Then
        assertThat(status.statusCode()).isEqualTo(401);
        assertThat(status.body()).contains("unauthorized");
        assertThat(stream.statusCode()).isEqualTo(401);
    }

    @Test
    void agentEndpoints_wrongSecret_rejected401SameBody() throws Exception {
        // Given / When：错误密钥与缺失密钥同体（不泄露鉴别信息）
        HttpResponse<String> response = get("/api/agents/status/any-task", "wrong-secret");
        // Then
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("unauthorized");
    }

    @Test
    void agentEndpoints_correctSecret_passesThrough() throws Exception {
        // Given / When：合法密钥（404 由端点语义给出，过滤器放行即证据）
        HttpResponse<String> response = get("/api/agents/status/any-task", "e2e-shared-secret");
        // Then
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("Task not found");
    }

    @Test
    void healthEndpoint_notGuarded() throws Exception {
        // Given / When / Then：探活不经过滤器
        HttpResponse<String> response = get("/health", null);
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> get(String path, String secret) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path)).timeout(TIMEOUT).GET();
        if (secret != null) {
            builder.header("X-Engine-Secret", secret);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 快速脚本执行器：立即发 answer 收尾（本测试不触达执行面，仅装配需要）。 */
    @TestConfiguration
    static class QuickExecutorConfig {
        @Bean
        DaTaskExecutor quickDaTaskExecutor() {
            return (DaTaskExecution execution) -> {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("type", "answer");
                data.put("index", 0);
                data.put("payload", Map.of("output", "done"));
                QueryChunk chunk = new QueryChunk(QueryChunk.TYPE_CHUNK, data);
                for (DaEvent event : execution.translator().onChunk(chunk)) {
                    execution.buffer().push(execution.taskId(), event.event(), event.data());
                }
                for (DaEvent event : execution.translator().onStreamClosed()) {
                    execution.buffer().push(execution.taskId(), event.event(), event.data());
                }
                DaHandlerTaskExecutor.settle(execution);
            };
        }
    }
}
