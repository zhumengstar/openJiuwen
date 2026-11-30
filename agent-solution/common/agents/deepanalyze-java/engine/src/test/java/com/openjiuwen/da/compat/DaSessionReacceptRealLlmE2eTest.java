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
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * compat 面（/api/agents/run 直调 streamQuery 的 unmanaged 路径）的真 LLM e2e——锁
 * 用户可见契约「完成即续跑受理」：该面槽位在 handler 收尾释放是既有行为。
 * managed/A2A 面的窗口消除需要 runtime 侧在最终 done 下发前释放槽位。
 *
 * <p>Env（类级 @EnabledIf，先于 Spring 上下文）：OPENJIUWEN_API_KEY／OPENJIUWEN_BASE_URL／
 * OPENJIUWEN_MODEL。</p>
 *
 * @since 0.1.4
 */
@SpringBootTest(classes = DeepAnalyzeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=${OPENJIUWEN_API_KEY:}",
                "deepanalyze.model.backend.base_url=${OPENJIUWEN_BASE_URL:}",
                "deepanalyze.model.model.model=${OPENJIUWEN_MODEL:glm-5.3-flash}",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false",
                "deepanalyze.compat.require-session-binding=false"})
@org.junit.jupiter.api.condition.EnabledIf(
        "com.openjiuwen.da.compat.DaSessionReacceptRealLlmE2eTest#envReady")
class DaSessionReacceptRealLlmE2eTest {
    private static final String API_KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE_URL = System.getenv("OPENJIUWEN_BASE_URL");
    private static final String MODEL = System.getenv("OPENJIUWEN_MODEL");

    @LocalServerPort
    private int port;

    /**
     * 类级门控（先于 Spring 上下文构建）。
     *
     * @return 三环境变量齐备为 true
     */
    static boolean envReady() {
        return API_KEY != null && !API_KEY.isBlank() && BASE_URL != null && !BASE_URL.isBlank()
                && MODEL != null && !MODEL.isBlank();
    }

    /**
     * 任务完成后立即同会话续跑：应 200 completed。compat 面在 handler 收尾释放槽位是既有行为、
     * 无 stale busy 窗；A2A/managed 面由 runtime 侧在最终 done 下发前释放槽位。
     *
     * @throws Exception 模型调用或断言失败
     */
    @Test
    void completedTask_immediateSameSessionFollowup_isAccepted() throws Exception {
        String sessionId = "e2e-reaccept-" + System.currentTimeMillis();
        HttpResponse<String> first = postRun(sessionId, "用一句话回答：1+1 等于几？不要调用工具。",
                Duration.ofSeconds(240));
        assertThat(first.statusCode()).as("首个任务正常完成").isEqualTo(200);
        assertThat(first.body()).contains("\"status\":\"completed\"");

        // compat 面（unmanaged）尾部释放是既有行为——立即续跑受理是本面的稳定契约
        HttpResponse<String> followup = postRun(sessionId, "用一句话回答：2+2 等于几？不要调用工具。",
                Duration.ofSeconds(240));
        assertThat(followup.statusCode()).as("compat 面完成即续跑应受理（unmanaged 尾释放既有行为）")
                .isEqualTo(200);
        assertThat(followup.body()).contains("\"status\":\"completed\"").contains("\"output\"");
    }

    private HttpResponse<String> postRun(String sessionId, String input, Duration timeout) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/agents/run"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"sessionId\":\"" + sessionId + "\",\"input\":\"" + input + "\"}"))
                .build();
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
                .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
