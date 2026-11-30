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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 服务间认证过滤器的非根 context path 部署 E2E：路径判定经
 * getServletPath，context path 不得绕过认证分支。
 *
 * @since 0.1.1
 */
@SpringBootTest(classes = {DeepAnalyzeApplication.class,
        DaServiceAuthContextPathE2ETest.QuickExecutorConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.servlet.context-path=/da",
                "deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=e2e-test-key",
                "deepanalyze.model.backend.base_url=http://127.0.0.1:9",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.auth.enabled=true",
                "deepanalyze.auth.engine-secret=e2e-shared-secret"})
class DaServiceAuthContextPathE2ETest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @LocalServerPort
    private int port;

    @Test
    void agentEndpoint_underContextPath_withoutSecret_rejected401() throws Exception {
        // Given / When：/da/api/agents/** 不带密钥
        HttpResponse<String> response = get("/da/api/agents/status/any-task", null);
        // Then：认证分支照常命中（不被 context path 绕过）
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("unauthorized");
    }

    @Test
    void agentEndpoint_underContextPath_withSecret_passesThrough() throws Exception {
        // Given / When / Then：合法密钥放行（404 由端点语义给出）
        assertThat(get("/da/api/agents/status/any-task", "e2e-shared-secret").statusCode()).isEqualTo(404);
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
                com.openjiuwen.service.spec.dto.QueryChunk chunk =
                        new com.openjiuwen.service.spec.dto.QueryChunk(
                                com.openjiuwen.service.spec.dto.QueryChunk.TYPE_CHUNK, data);
                for (DaEvent event : execution.translator().onChunk(chunk)) {
                    execution.buffer().push(execution.taskId(), event.event(), event.data());
                }
                DaHandlerTaskExecutor.settle(execution);
            };
        }
    }
}
