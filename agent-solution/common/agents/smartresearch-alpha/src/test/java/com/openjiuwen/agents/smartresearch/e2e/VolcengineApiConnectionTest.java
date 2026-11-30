/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * Volcano 网关连接冒烟：验证端点与 key 可用。
 *
 * <p>端点纪律与矩阵测试同款（SmartResearchRealLlmMatrixE2eTest 的家规）：租户网关
 * 端点不硬编码进公共仓——VOLCANO_COMPLETIONS_URL 全量覆盖 + key 在场才跑，缺 env
 * 即 assumeTrue 跳过（连接冒烟本就只在持有网关的机器上有意义）。
 */
class VolcengineApiConnectionTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(VolcengineApiConnectionTest.class.getName());

    /** 完整 completions URL（租户网关由环境注入，公共仓无缺省值）。 */
    private static final String VOLCANO_COMPLETIONS_URL =
            System.getenv("VOLCANO_COMPLETIONS_URL");
    private static final String VOLCANO_API_KEY = System.getenv("VOLCANO_API_KEY");

    @Test
    void testApiConnection() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            VOLCANO_COMPLETIONS_URL != null && !VOLCANO_COMPLETIONS_URL.isBlank()
                && VOLCANO_API_KEY != null && !VOLCANO_API_KEY.isBlank(),
            "VOLCANO_COMPLETIONS_URL / VOLCANO_API_KEY 未设置，跳过连接测试");

        // key 任何部分不回显（含长度）——只记录端点域名之外的信息量的最小集
        LOG.info("Testing volcano API connection...");

        // 简单的 chat completion 请求
        String requestBody = String.format(Locale.ROOT, """
            {
                "model": "deepseek-v4-flash",
                "messages": [{"role": "user", "content": "Hello"}],
                "max_tokens": 10
            }
            """);

        HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(VOLCANO_COMPLETIONS_URL))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + VOLCANO_API_KEY)
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
            .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        LOG.info("Response status: " + response.statusCode());

        // 验证响应
        assertThat(response.statusCode())
            .as("API 应该返回 200 OK，但返回了 %d: %s", response.statusCode(), response.body())
            .isEqualTo(200);

        assertThat(response.body())
            .as("响应应该包含 choices")
            .contains("choices");
    }
}