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
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 同步口会话忙 409 的真 LLM e2e——同会话并发两任务，ext 会话槽位守卫
 * 真拒绝其中一个，真实链路（守卫 → AgentFailureDescriptor 异常 → 真实执行线程
 * → executeGuarded → translator → error 信封 code → 同步口分流）全通：被拒者
 * 409 + ENGINE_BUSY + 结构化体，另一任务 200 completed。
 *
 * <p>契约按「恰一个 409」断言（不预设哪个先进守卫——两任务对装配时序交换对称，
 * AgentInstanceManager.acquire 占位先于 agent 构造，装配进行中亦拒）；守卫缺席时
 * 两响应皆 200，测试红即为部署形态发现。注意：Spring 全栈 + 真 LLM 的靴子形态
 * 在本仓尚无已跑绿的先例（DaRecordRealLlmE2eTest 缺 PG env 常年 skip），
 * 首次运行同时验证该靴子本身。</p>
 *
 * <p>Env（类级 @EnabledIf，先于 Spring 上下文——缺任一 skipped 可见）：
 * OPENJIUWEN_API_KEY／OPENJIUWEN_BASE_URL／OPENJIUWEN_MODEL。</p>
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
        "com.openjiuwen.da.compat.DaBusySyncRealLlmE2eTest#envReady")
class DaBusySyncRealLlmE2eTest {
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
     * 同会话并发两任务：长生成任务占住会话槽位，第二个任务被 ext 守卫拒绝——
     * 被拒者 409 + code=ENGINE_BUSY 的结构化失败体，另一者 200 completed。
     *
     * @throws Exception 模型调用或断言失败
     */
    @Test
    void concurrentSameSession_exactlyOneRunRejected409Busy() throws Exception {
        String sessionId = "e2e-busy-" + System.currentTimeMillis();
        ExecutorService side = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            Future<HttpResponse<String>> longTask = side.submit(() -> postRun(sessionId,
                    "请写一篇不少于 1500 字的短文，主题：灯塔与守塔人。"
                            + "直接写正文，不要调用任何工具。",
                    Duration.ofSeconds(240)));
            Thread.sleep(2_000L);
            HttpResponse<String> second = postRun(sessionId,
                    "用一句话回答：1+1 等于几？不要调用工具。", Duration.ofSeconds(240));
            HttpResponse<String> first = longTask.get(240L, TimeUnit.SECONDS);

            List<HttpResponse<String>> responses = List.of(first, second);
            long busyCount = responses.stream().filter(r -> r.statusCode() == 409).count();
            assertThat(busyCount).as("同会话并发两任务恰一个被守卫拒（409）；"
                    + "两响应皆 200＝守卫缺席，或 A 快败先释放槽位（查 A 响应体与启动日志）——"
                    + "红为部署形态发现").isEqualTo(1);
            HttpResponse<String> rejected = first.statusCode() == 409 ? first : second;
            HttpResponse<String> accepted = first.statusCode() == 409 ? second : first;
            // 契约面＝状态码＋结构化 code（Conversation busy 原文或等效结构化体均可，
            // 不锁定 ext 的英文措辞）
            assertThat(rejected.statusCode()).isEqualTo(409);
            assertThat(rejected.body()).contains("\"status\":\"failed\"")
                    .contains("\"code\":\"ENGINE_BUSY\"");
            assertThat(accepted.statusCode()).isEqualTo(200);
            assertThat(accepted.body()).contains("\"status\":\"completed\"");
        } finally {
            side.shutdown();
            // 失败路径下长任务线程最多再跑满其 240s 有界等待——尽力收口，超时补中断
            // （HttpClient.send 可中断），不挂死测试线程
            if (!side.awaitTermination(10L, TimeUnit.SECONDS)) {
                side.shutdownNow();
            }
        }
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
