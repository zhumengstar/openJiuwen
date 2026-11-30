/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * Volcengine API smoke test — verifies LLM connectivity and thinking mode support.
 *
 * <p>This test bypasses SmartResearch's tool-calling pipeline and directly tests the
 * volcengine API endpoint to verify:
 * <ul>
 *   <li>API authentication works</li>
 *   <li>Models respond correctly</li>
 *   <li>Thinking modes are supported (where applicable)</li>
 * </ul>
 *
 * <p>Note: SmartResearch's full pipeline uses tool calling, which has incompatible format
 * with volcengine API. This smoke test verifies the underlying LLM connectivity.
 *
 * <p>Env required: {@code VOLCANO_API_KEY} + {@code VOLCANO_COMPATIBLE_URL}
 * （租户网关 base，如 {@code https://<网关域名>/compatible}——端点纪律与矩阵测试同款：
 * 私有网关不硬编码进公共仓，缺 env 即跳过）。本网关路径回 Anthropic 形态响应
 * （content 数组），与 OpenAI 形态（choices）的 /v1/chat/completions 路径不同。
 */
class VolcengineApiSmokeTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(VolcengineApiSmokeTest.class.getName());

    private static final String VOLCANO_COMPATIBLE_URL = System.getenv("VOLCANO_COMPATIBLE_URL");
    private static final String VOLCANO_API_KEY = System.getenv("VOLCANO_API_KEY");

    private static boolean envPresent() {
        return VOLCANO_API_KEY != null && !VOLCANO_API_KEY.isBlank()
                && VOLCANO_COMPATIBLE_URL != null && !VOLCANO_COMPATIBLE_URL.isBlank();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "deepseek-v4-flash",
        "glm-5.3-flash",
        "qwen3.8-flash"
    })
    void modelRespondsSuccessfully(String model) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(envPresent(),
            "VOLCANO_API_KEY / VOLCANO_COMPATIBLE_URL 未设置，跳过 smoke test");

        // Simple request without tools
        String requestBody = String.format(Locale.ROOT, """
            {
                "model": "%s",
                "messages": [{"role": "user", "content": "Say hello in 5 words."}],
                "max_tokens": 50
            }
            """, model);

        String body = makeRequest(requestBody);

        // Volcengine API returns Anthropic format (content array), not OpenAI format (choices)
        assertThat(body)
            .as("Response should contain content (Anthropic format)")
            .contains("\"content\"");

        // Verify response has content blocks (thinking or text)
        assertThat(body)
            .as("Response should contain content blocks")
            .containsPattern("\"type\":\\s*\"(thinking|text)\"");

        LOG.info(String.format(Locale.ROOT, "✅ %s: API response OK (Anthropic format)%n", model));
    }

    @Test
    void deepseekThinkingModeOnOff() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(envPresent(),
            "VOLCANO_API_KEY / VOLCANO_COMPATIBLE_URL 未设置，跳过 thinking mode test");

        // Test thinking OFF
        String requestBodyOff = """
            {
                "model": "deepseek-v4-flash",
                "messages": [{"role": "user", "content": "What is 2+2?"}],
                "max_tokens": 50,
                "thinking": {"type": "disabled"}
            }
            """;

        String responseOff = makeRequest(requestBodyOff);
        assertThat(responseOff).contains("\"content\"");
        // Thinking OFF should not have thinking block (or have minimal thinking)
        LOG.info("✅ DeepSeek thinking OFF: OK");

        // Test thinking ON
        String requestBodyOn = """
            {
                "model": "deepseek-v4-flash",
                "messages": [{"role": "user", "content": "What is 2+2?"}],
                "max_tokens": 100,
                "thinking": {"type": "enabled"}
            }
            """;

        String responseOn = makeRequest(requestBodyOn);
        assertThat(responseOn).contains("\"content\"");
        // Thinking ON should have thinking block (format may vary: "type":"thinking" or "type": "thinking")
        assertThat(responseOn).containsPattern("\"type\"\\s*:\\s*\"thinking\"");
        LOG.info("✅ DeepSeek thinking ON: OK (has thinking block)");
    }

    private String makeRequest(String requestBody) throws Exception {
        HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(VOLCANO_COMPATIBLE_URL + "/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + VOLCANO_API_KEY)
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
            .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
            .as("API should return 200 OK, but got %d: %s", response.statusCode(), response.body())
            .isEqualTo(200);

        return response.body();
    }
}