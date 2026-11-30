/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.ping;

import com.wealthpilot.common.config.WealthpilotProperties;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 对真实 LLM 网关的 ping 冒烟 IT（对齐计划 Phase 2 验收：ok/latency_ms/preview）。
 * 默认 @Disabled（CI 无网关凭据）；冒烟时打开并从环境注入凭据（严禁写进仓库文件）：
 * <pre>
 * source /c/code/WealthPilot-java/.env 后 export，或：
 * WEALTHPILOT_LLM_BASE_URL=... WEALTHPILOT_LLM_TOKEN=... \
 * mvn -pl wealthpilot-agent -am test -Dtest=ModelPingManualIT \
 * -Dsurefire.failIfNoSpecifiedTests=false \
 * "-Djunit.jupiter.conditions.deactivate=*"
 * </pre>
 * 注意：deactivate 必须用通配符 *（@Disabled 的处理器是 engine 包的 DisabledCondition，
 * 写 api.condition 包 FQCN 不生效）；必须带 -am（本地仓库的旧 wealthpilot-common jar
 * 缺 WealthpilotProperties，不 -am 会 NoClassDefFoundError）。
 * base_url 允许带 /compatible 后缀（Python .env 原值）：ModelFactory.normalizeBaseUrl
 * 会剥掉它命中网关 OpenAI 协议路由（spike 结论，2026-09-07）。
 */
@Disabled("需要真实 LLM 网关凭据（env 注入），仅冒烟时手动打开")
class ModelPingManualIT {
    private static final Logger log = LoggerFactory.getLogger(ModelPingManualIT.class);

    @Test
    void smoke_pingThinkingAndNoThinking() {
        String baseUrl = System.getenv("WEALTHPILOT_LLM_BASE_URL");
        String token = System.getenv("WEALTHPILOT_LLM_TOKEN");
        assumeTrue(baseUrl != null && !baseUrl.isBlank() && token != null && !token.isBlank(),
                "未注入 WEALTHPILOT_LLM_BASE_URL / WEALTHPILOT_LLM_TOKEN，跳过");
        String mainModel = envOr("WEALTHPILOT_LLM_MODEL", "glm-5.3");
        String impressionModel = envOr("WEALTHPILOT_LLM_IMPRESSION_MODEL", "deepseek-v4-flash");

        ModelPingService service = new ModelPingService(new WealthpilotProperties());

        // 1) 主对话用途：thinking 模板（budget 传 null → ping 内回落 1024，对齐 Python or 1024）
        ModelPingService.PingResult thinking = service.ping(baseUrl, token, mainModel, null, true);
        log.info("[IT] ping(thinking) ok={} latency_ms={} preview={} error={}",
                thinking.ok(), thinking.latencyMs(), thinking.preview(), thinking.error());
        assertThat(thinking.ok()).as("thinking ping error=%s", thinking.error()).isTrue();
        assertThat(thinking.latencyMs()).isPositive();

        // 2) 初印象用途：低思考档模板（spike：reasoning_effort=low，首字应显著更快）
        ModelPingService.PingResult noThinking = service.ping(baseUrl, token, impressionModel, null, false);
        log.info("[IT] ping(no-thinking) ok={} latency_ms={} preview={} error={}",
                noThinking.ok(), noThinking.latencyMs(), noThinking.preview(), noThinking.error());
        assertThat(noThinking.ok()).as("no-thinking ping error=%s", noThinking.error()).isTrue();

        // 不强制 preview 非空：spike 实证本网关模型"始终思考"，reasoning 偶发吃满
        // PING_MAX_TOKENS（finish_reason=length）时正文为空但连通性成立（ok=true）。
        assertThat(noThinking.preview()).isNotNull();
    }

    private static String envOr(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
